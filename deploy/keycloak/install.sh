# Installs or updates HookFerry's Keycloak (M1-2, M1-3, M1-4). Run it from the repository root in Git Bash or a POSIX
# shell, followed by the Compose command of the stack, after every change to deploy/.env or update:
#
#   deploy/keycloak/install.sh docker compose -f deploy/docker-compose.yml --profile app
#
# Keycloak starts with no account at all. This script:
#   1. starts Keycloak and waits until it is ready (its database and the hookferry realm are then in place);
#   2. with Keycloak stopped, creates a temporary bootstrap account with a random name and password (the only way in
#      without an administrator's password), then starts Keycloak again;
#   3. through that account, once: turns on brute-force detection and a password policy in the master realm, and
#      creates the administrator hookferry-admin with the admin role, a random one-time password and the required
#      action to change it. It never changes an existing account;
#   4. at every run (M1-4): sets the master realm's frontend URL to the admin port's address, KC_HOSTNAME_ADMIN, so the
#      administrator's sign-in stays on that port; and (M1-3): sets the hookferry-bff client's secret from HOOKFERRY_BFF_CLIENT_SECRET, its redirect URI to
#      <dashboard>/api/auth/callback, its scope to the role hookferry-admin and the realm roles in its ID tokens, and
#      turns off the realm's request for an email address and a name at sign-in;
#      and (M1-4): sets the service accounts' secrets, hookferry-ingestion's from HOOKFERRY_INGESTION_CLIENT_SECRET and
#      hookferry-delivery's from HOOKFERRY_DELIVERY_CLIENT_SECRET, the realm's access tokens to 5 minutes, and the
#      realm's SSO timeouts to the BFF's session timeouts, HOOKFERRY_SESSION_IDLE_TIMEOUT and
#      HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT (30m and 8h unless set), so a session's tokens can be refreshed as long as
#      the session lasts;
#   5. once (M1-3): creates the dashboard user, HOOKFERRY_DASHBOARD_USERNAME or operator, in the hookferry realm, with
#      the role hookferry-admin, a random one-time password and the required action to change it;
#   6. deletes the temporary account, also when a step failed;
#   7. prints each one-time password it created once, to this terminal only. It is written to no file and no log.
#      Keycloak asks for a new password at the first sign-in: the administrator's on
#      http://127.0.0.1:<admin port>/auth/admin/, the dashboard user's on the dashboard.
#
# Passwords and the client secrets reach Keycloak's tools only through environment variables of one command
# (kc.sh bootstrap-admin's --password:env, kcadm.sh's KC_CLI_PASSWORD) and through standard input, never as
# command-line arguments. The client secrets and timeouts are read from the Compose command's own variables
# (deploy/.env).
set -eu

if [ "$#" -eq 0 ]; then
  echo "usage: $0 docker compose -f deploy/docker-compose.yml [-f ...] --profile app [...]" >&2
  exit 2
fi

# Git Bash would rewrite the container paths below into Windows paths.
MSYS_NO_PATHCONV=1
export MSYS_NO_PATHCONV
ADMIN=hookferry-admin

if ! "$@" config --services | grep -qx keycloak; then
  echo "This Compose command has no keycloak service: add --profile app" >&2
  exit 2
fi

random() {
  od -An -tx1 -N24 /dev/urandom | tr -d ' \n'
}

# A variable of the Compose command's environment, deploy/.env included; empty when unset. Read, never printed.
compose_variable() {
  "$@" config --environment | sed -n "s/^$VARIABLE=//p" | tail -n 1
}

# A client secret from the Compose command's variables: at least 32 letters, digits, - or _. Read, never printed.
client_secret() {
  name=$1
  shift
  secret=$(compose_variable "$@")
  case "$secret" in
    "" | *[!A-Za-z0-9_-]*)
      echo "$name must be set in deploy/.env, with letters, digits, - and _ only" >&2
      exit 2 ;;
  esac
  if [ "${#secret}" -lt 32 ]; then
    echo "$name must have at least 32 characters" >&2
    exit 2
  fi
  printf '%s' "$secret"
}

# A session timeout in seconds, from <n>s, <n>m or <n>h as the BFF reads it; the BFF's default when unset.
timeout_seconds() {
  name=$1
  default=$2
  shift 2
  value=$(compose_variable "$@")
  value=${value:-$default}
  number=${value%?}
  case "$value" in
    *[!0-9smh]* | [!1-9]* | *[0-9]) unit=invalid ;;
    *s) unit=1 ;;
    *m) unit=60 ;;
    *h) unit=3600 ;;
  esac
  case "$number" in
    "" | *[!0-9]*) unit=invalid ;;
  esac
  if [ "$unit" = invalid ] || [ "${#number}" -gt 6 ]; then
    echo "$name must be a whole number of seconds, minutes or hours, such as 30m or 8h" >&2
    exit 2
  fi
  echo $((number * unit))
}

VARIABLE=HOOKFERRY_BFF_CLIENT_SECRET
CLIENT_SECRET=$(client_secret "$VARIABLE" "$@")
VARIABLE=HOOKFERRY_INGESTION_CLIENT_SECRET
INGESTION_SECRET=$(client_secret "$VARIABLE" "$@")
VARIABLE=HOOKFERRY_DELIVERY_CLIENT_SECRET
DELIVERY_SECRET=$(client_secret "$VARIABLE" "$@")
if [ "$INGESTION_SECRET" = "$DELIVERY_SECRET" ] || [ "$INGESTION_SECRET" = "$CLIENT_SECRET" ] \
    || [ "$DELIVERY_SECRET" = "$CLIENT_SECRET" ]; then
  echo "HOOKFERRY_BFF_CLIENT_SECRET, HOOKFERRY_INGESTION_CLIENT_SECRET and HOOKFERRY_DELIVERY_CLIENT_SECRET must differ" >&2
  exit 2
fi
VARIABLE=HOOKFERRY_SESSION_IDLE_TIMEOUT
SSO_IDLE=$(timeout_seconds "$VARIABLE" 30m "$@")
VARIABLE=HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT
SSO_MAX=$(timeout_seconds "$VARIABLE" 8h "$@")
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
  DASHBOARD_PASSWORD INGESTION_SECRET DELIVERY_SECRET SSO_IDLE SSO_MAX

echo "Creating a temporary bootstrap account (Keycloak is stopped meanwhile)"
"$@" stop keycloak
"$@" run --rm --no-deps -e BOOTSTRAP_USER -e BOOTSTRAP_PASSWORD keycloak \
  bootstrap-admin user --username:env BOOTSTRAP_USER --password:env BOOTSTRAP_PASSWORD --no-prompt --optimized \
  >/dev/null
"$@" up -d --wait keycloak

echo "Updating Keycloak, then removing the temporary account"
# The script runs inside the container; its own text holds no secret. kcadm.sh reads the bootstrap password from
# KC_CLI_PASSWORD; passwords and the client secrets reach Keycloak in JSON on standard input. Its standard output is
# only the lines that say which accounts it created.
created=$("$@" exec -T -e KC_CLI_PASSWORD="$BOOTSTRAP_PASSWORD" -e BOOTSTRAP_USER -e ADMIN -e ADMIN_PASSWORD \
  -e CREATE_ADMIN -e CLIENT_SECRET -e DASHBOARD_USER -e DASHBOARD_PASSWORD -e INGESTION_SECRET -e DELIVERY_SECRET \
  -e SSO_IDLE -e SSO_MAX keycloak bash -s <<'IN_CONTAINER'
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

# The realm's SSO session lasts as long as the BFF's, whose refresh token it backs (TD-70); access tokens last 5
# minutes, and the BFF refreshes them (M1-4).
kcadm update realms/hookferry -s "ssoSessionIdleTimeout=$SSO_IDLE" -s "ssoSessionMaxLifespan=$SSO_MAX" \
  -s accessTokenLifespan=300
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
# Ingestion's audience in the BFF's access tokens, for its status API (M1-9). Installs older than M1-9 imported the
# realm without it.
if ! kcadm get "clients/$client/protocol-mappers/models" -r hookferry --fields name --format csv --noquotes \
    | grep -qx 'audience hookferry-ingestion'; then
  printf '%s' '{"name":"audience hookferry-ingestion","protocol":"openid-connect","protocolMapper":"oidc-audience-mapper","config":{"included.client.audience":"hookferry-ingestion","access.token.claim":"true","id.token.claim":"false","introspection.token.claim":"true"}}' \
    | kcadm create "clients/$client/protocol-mappers/models" -r hookferry -f - >/dev/null
fi

# The service accounts' secrets (M1-4), in JSON on standard input. Their clients, scopes and audience come from the
# realm file.
for account in ingestion delivery; do
  if [ "$account" = ingestion ]; then secret=$INGESTION_SECRET; else secret=$DELIVERY_SECRET; fi
  client=$(kcadm get clients -r hookferry -q clientId="hookferry-$account" --fields id --format csv --noquotes)
  printf '{"secret":"%s"}' "$secret" | kcadm update "clients/$client" -r hookferry --merge -f - >/dev/null
done

if [ -z "$(id_of users hookferry username="$DASHBOARD_USER")" ]; then
  printf '{"username":"%s","enabled":true,"requiredActions":["UPDATE_PASSWORD"],"credentials":[{"type":"password","value":"%s","temporary":true}]}' \
    "$DASHBOARD_USER" "$DASHBOARD_PASSWORD" | kcadm create users -r hookferry -f - >/dev/null
  kcadm add-roles -r hookferry --uusername "$DASHBOARD_USER" --rolename hookferry-admin
  echo "created $DASHBOARD_USER"
fi

# Last: the master realm's sign-in pages on the admin port (M1-4 fix). Without this, Keycloak builds their links and
# form actions from KC_HOSTNAME, the dashboard's address, whose edge refuses the master realm, so the administrator
# could not sign in. KC_HOSTNAME_ADMIN is the admin port's address, as Compose gives it to Keycloak. The change makes
# the token kcadm holds name an issuer the realm no longer has, so kcadm signs in again, for the bootstrap account's
# removal.
kcadm update realms/master -s "attributes.frontendUrl=$KC_HOSTNAME_ADMIN"
kcadm config credentials --server http://127.0.0.1:8080/auth --realm master --user "$BOOTSTRAP_USER" >/dev/null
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
echo "Updated: the master realm's sign-in address (the admin port); the BFF client's secret, redirect URI, role scope"
echo "and ID-token roles; the service accounts' secrets;"
echo "the realm's SSO timeouts (${SSO_IDLE}s idle, ${SSO_MAX}s at most) and access-token lifespan (300s)."
