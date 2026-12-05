# Installs or updates HookFerry's Keycloak (M1-2, M1-3). Run it from the repository root in Git Bash or a POSIX shell,
# followed by the Compose command of the stack, auth profile included, after every change to deploy/.env or update:
#
#   deploy/keycloak/install.sh docker compose -f deploy/docker-compose.yml --profile app --profile auth
#
# Keycloak starts with no account at all. This script:
#   1. starts Keycloak and waits until it is ready (its database and the hookferry realm are then in place);
#   2. with Keycloak stopped, creates a temporary bootstrap account with a random name and password (the only way in
#      without an administrator's password), then starts Keycloak again;
#   3. through that account, once: turns on brute-force detection and a password policy in the master realm, and
#      creates the administrator hookferry-admin with the admin role, a random one-time password and the required
#      action to change it. It never changes an existing account;
#   4. at every run (M1-3): sets the hookferry-bff client's secret from HOOKFERRY_BFF_CLIENT_SECRET, its redirect URI to
#      <dashboard>/api/auth/callback, its scope to the role hookferry-admin and the realm roles in its ID tokens, the
#      realm's SSO timeouts to the BFF's defaults (30 minutes idle, 8 hours at most), and turns off the realm's request
#      for an email address and a name at sign-in;
#   5. once (M1-3): creates the dashboard user, HOOKFERRY_DASHBOARD_USERNAME or operator, in the hookferry realm, with
#      the role hookferry-admin, a random one-time password and the required action to change it;
#   6. deletes the temporary account, also when a step failed;
#   7. prints each one-time password it created once, to this terminal only. It is written to no file and no log.
#      Keycloak asks for a new password at the first sign-in: the administrator's on
#      http://127.0.0.1:<admin port>/auth/admin/, the dashboard user's on the dashboard.
#
# Passwords and the client secret reach Keycloak's tools only through environment variables of one command
# (kc.sh bootstrap-admin's --password:env, kcadm.sh's KC_CLI_PASSWORD) and through standard input, never as
# command-line arguments. The client secret is read from the Compose command's own variables (deploy/.env).
set -eu

if [ "$#" -eq 0 ]; then
  echo "usage: $0 docker compose -f deploy/docker-compose.yml [-f ...] --profile auth [...]" >&2
  exit 2
fi

# Git Bash would rewrite the container paths below into Windows paths.
MSYS_NO_PATHCONV=1
export MSYS_NO_PATHCONV
ADMIN=hookferry-admin

if ! "$@" config --services | grep -qx keycloak; then
  echo "This Compose command has no keycloak service: add --profile auth" >&2
  exit 2
fi

random() {
  od -An -tx1 -N24 /dev/urandom | tr -d ' \n'
}

# A variable of the Compose command's environment, deploy/.env included; empty when unset. Read, never printed.
compose_variable() {
  "$@" config --environment | sed -n "s/^$VARIABLE=//p" | tail -n 1
}

VARIABLE=HOOKFERRY_BFF_CLIENT_SECRET
CLIENT_SECRET=$(compose_variable "$@")
case "$CLIENT_SECRET" in
  "" | *[!A-Za-z0-9_-]*)
    echo "HOOKFERRY_BFF_CLIENT_SECRET must be set in deploy/.env, with letters, digits, - and _ only" >&2
    exit 2 ;;
esac
if [ "${#CLIENT_SECRET}" -lt 32 ]; then
  echo "HOOKFERRY_BFF_CLIENT_SECRET must have at least 32 characters" >&2
  exit 2
fi
VARIABLE=HOOKFERRY_DASHBOARD_USERNAME
DASHBOARD_USER=$(compose_variable "$@")
DASHBOARD_USER=${DASHBOARD_USER:-operator}
case "$DASHBOARD_USER" in
  "" | [!a-z0-9]* | *[!a-z0-9._-]*)
    echo "HOOKFERRY_DASHBOARD_USERNAME must start with a lower-case letter or digit and hold only a-z, 0-9, ., _ and -" >&2
    exit 2 ;;
esac

admin_exists() {
  "$@" exec -T postgres psql --no-psqlrc --quiet --tuples-only --no-align --username=postgres \
    --dbname=hookferry_keycloak --command="select count(*) from user_entity u join realm r on r.id = u.realm_id
      where r.name = 'master' and u.username = '$ADMIN'"
}

echo "Starting Keycloak (the first start creates its database and imports the realm; this can take a few minutes)"
"$@" up -d --wait keycloak

# A failed query stops the script (set -e): it never guesses whether the account exists.
count=$(admin_exists "$@")
if [ "$count" = "0" ]; then
  CREATE_ADMIN=true
else
  CREATE_ADMIN=false
fi

BOOTSTRAP_USER="hookferry-install-$(random | cut -c1-12)"
BOOTSTRAP_PASSWORD="$(random)"
ADMIN_PASSWORD="$(random)"
DASHBOARD_PASSWORD="$(random)"
export BOOTSTRAP_USER BOOTSTRAP_PASSWORD ADMIN ADMIN_PASSWORD CREATE_ADMIN CLIENT_SECRET DASHBOARD_USER \
  DASHBOARD_PASSWORD

echo "Creating a temporary bootstrap account (Keycloak is stopped meanwhile)"
"$@" stop keycloak
"$@" run --rm --no-deps -e BOOTSTRAP_USER -e BOOTSTRAP_PASSWORD keycloak \
  bootstrap-admin user --username:env BOOTSTRAP_USER --password:env BOOTSTRAP_PASSWORD --no-prompt --optimized \
  >/dev/null
"$@" up -d --wait keycloak

echo "Updating Keycloak, then removing the temporary account"
# The script runs inside the container; its own text holds no secret. kcadm.sh reads the bootstrap password from
# KC_CLI_PASSWORD; passwords and the client secret reach Keycloak in JSON on standard input. Its standard output is
# only the lines that say which accounts it created.
created=$("$@" exec -T -e KC_CLI_PASSWORD="$BOOTSTRAP_PASSWORD" -e BOOTSTRAP_USER -e ADMIN -e ADMIN_PASSWORD \
  -e CREATE_ADMIN -e CLIENT_SECRET -e DASHBOARD_USER -e DASHBOARD_PASSWORD keycloak bash -s <<'IN_CONTAINER'
set -eu
config=/tmp/kcadm-install.config
kcadm() { /opt/keycloak/bin/kcadm.sh "$@" --config "$config"; }
id_of() { kcadm get "$1" -r "$2" -q exact=true -q "$3" --fields id --format csv --noquotes; }
remove_bootstrap() {
  bootstrap_id=$(id_of users master username="$BOOTSTRAP_USER") && kcadm delete "users/$bootstrap_id" -r master
  rm -f "$config"
}
kcadm config credentials --server http://127.0.0.1:8080/auth --realm master --user "$BOOTSTRAP_USER" >/dev/null
trap remove_bootstrap EXIT

if [ "$CREATE_ADMIN" = true ]; then
  # The master realm holds the administrators: the same protection as the hookferry realm.
  kcadm update realms/master -s bruteForceProtected=true -s permanentLockout=false -s failureFactor=5 \
    -s waitIncrementSeconds=60 -s maxFailureWaitSeconds=900 -s maxDeltaTimeSeconds=43200 \
    -s quickLoginCheckMilliSeconds=1000 -s minimumQuickLoginWaitSeconds=60 \
    -s 'passwordPolicy=length(12) and notUsername and maxLength(128)'
  printf '{"username":"%s","enabled":true,"requiredActions":["UPDATE_PASSWORD"],"credentials":[{"type":"password","value":"%s","temporary":true}]}' \
    "$ADMIN" "$ADMIN_PASSWORD" | kcadm create users -r master -f - >/dev/null
  kcadm add-roles -r master --uusername "$ADMIN" --rolename admin
  echo "created $ADMIN"
fi

# The realm's SSO session never ends before the BFF's: 30 minutes idle and 8 hours at most, the BFF's defaults.
kcadm update realms/hookferry -s ssoSessionIdleTimeout=1800 -s ssoSessionMaxLifespan=28800
# Keycloak 26 asks every user for an email address and a name at sign-in (the required action VERIFY_PROFILE). The
# dashboard's operator account holds no personal data, so the realm does not ask.
kcadm update authentication/required-actions/VERIFY_PROFILE -r hookferry -s enabled=false

# The BFF's client: its secret, the BFF's callback, the one realm role its tokens may carry, and the realm roles in its
# ID tokens, from which the BFF answers /api/session. The secret's JSON goes in on standard input.
client=$(kcadm get clients -r hookferry -q clientId=hookferry-bff --fields id --format csv --noquotes)
printf '{"secret":"%s"}' "$CLIENT_SECRET" | kcadm update "clients/$client" -r hookferry --merge -f - >/dev/null
kcadm update "clients/$client" -r hookferry \
  -s "redirectUris=[\"$HOOKFERRY_DASHBOARD_URL/api/auth/callback\"]" \
  -s "attributes.\"post.logout.redirect.uris\"=$HOOKFERRY_DASHBOARD_URL/login"
role=$(kcadm get roles/hookferry-admin -r hookferry --fields id --format csv --noquotes)
printf '[{"id":"%s","name":"hookferry-admin"}]' "$role" \
  | kcadm create "clients/$client/scope-mappings/realm" -r hookferry -f - >/dev/null
if ! kcadm get "clients/$client/protocol-mappers/models" -r hookferry --fields name --format csv --noquotes \
    | grep -qx 'realm roles in ID token'; then
  printf '%s' '{"name":"realm roles in ID token","protocol":"openid-connect","protocolMapper":"oidc-usermodel-realm-role-mapper","config":{"claim.name":"realm_access.roles","jsonType.label":"String","multivalued":"true","id.token.claim":"true","access.token.claim":"false","userinfo.token.claim":"false","introspection.token.claim":"false"}}' \
    | kcadm create "clients/$client/protocol-mappers/models" -r hookferry -f - >/dev/null
fi

if [ -z "$(id_of users hookferry username="$DASHBOARD_USER")" ]; then
  printf '{"username":"%s","enabled":true,"requiredActions":["UPDATE_PASSWORD"],"credentials":[{"type":"password","value":"%s","temporary":true}]}' \
    "$DASHBOARD_USER" "$DASHBOARD_PASSWORD" | kcadm create users -r hookferry -f - >/dev/null
  kcadm add-roles -r hookferry --uusername "$DASHBOARD_USER" --rolename hookferry-admin
  echo "created $DASHBOARD_USER"
fi
IN_CONTAINER
)

echo
if printf '%s\n' "$created" | grep -qx "created $ADMIN"; then
  echo "Keycloak's administrator: $ADMIN"
  echo "One-time password of $ADMIN (shown only now; Keycloak asks for a new one at the first sign-in): $ADMIN_PASSWORD"
  echo "Sign in on http://$("$@" port keycloak 8080)/auth/admin/"
else
  echo "Keycloak's administrator $ADMIN already exists: kept."
fi
if printf '%s\n' "$created" | grep -qx "created $DASHBOARD_USER"; then
  echo "The dashboard's user: $DASHBOARD_USER"
  echo "One-time password of $DASHBOARD_USER (shown only now; asked to change at the first sign-in): $DASHBOARD_PASSWORD"
else
  echo "The dashboard's user $DASHBOARD_USER already exists: kept."
fi
echo "Updated: the BFF client's secret, redirect URI, role scope and ID-token roles; the realm's SSO timeouts."
