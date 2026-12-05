#!/bin/sh
# Creates Keycloak's first administrator (M1-2), once. Run it from the repository root in Git Bash or a POSIX shell,
# followed by the Compose command of the stack, auth profile included:
#
#   deploy/keycloak/install.sh docker compose -f deploy/docker-compose.yml --profile app --profile auth
#
# Keycloak starts with no account at all. This script:
#   1. starts Keycloak and waits until it is ready (its database and the hookferry realm are then in place);
#   2. stops there if the administrator hookferry-admin already exists: it never changes an existing account;
#   3. with Keycloak stopped, creates a temporary bootstrap account with a random name and password (the only way
#      Keycloak allows the first account to be created), then starts Keycloak again;
#   4. through that account: turns on brute-force detection and a password policy in the master realm, creates
#      hookferry-admin with the admin role, a random one-time password and the required action to change it, and
#      deletes the temporary account;
#   5. prints the one-time password once, to this terminal only. It is written to no file and no log. Keycloak asks
#      for a new password at the first sign-in, on http://127.0.0.1:<admin port>/auth/admin/.
#
# Passwords reach Keycloak's tools only through environment variables of one command (kc.sh bootstrap-admin's
# --password:env, kcadm.sh's KC_CLI_PASSWORD) and through standard input, never as command-line arguments.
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

admin_exists() {
  "$@" exec -T postgres psql --no-psqlrc --quiet --tuples-only --no-align --username=postgres \
    --dbname=hookferry_keycloak --command="select count(*) from user_entity u join realm r on r.id = u.realm_id
      where r.name = 'master' and u.username = '$ADMIN'"
}

echo "Starting Keycloak (the first start creates its database and imports the realm; this can take a few minutes)"
"$@" up -d --wait keycloak

# A failed query stops the script (set -e): it never guesses whether the account exists.
count=$(admin_exists "$@")
if [ "$count" != "0" ]; then
  echo "Keycloak's administrator $ADMIN already exists: nothing changed."
  exit 0
fi

BOOTSTRAP_USER="hookferry-install-$(random | cut -c1-12)"
BOOTSTRAP_PASSWORD="$(random)"
ADMIN_PASSWORD="$(random)"
export BOOTSTRAP_USER BOOTSTRAP_PASSWORD ADMIN ADMIN_PASSWORD

echo "Creating a temporary bootstrap account (Keycloak is stopped meanwhile)"
"$@" stop keycloak
"$@" run --rm --no-deps -e BOOTSTRAP_USER -e BOOTSTRAP_PASSWORD keycloak \
  bootstrap-admin user --username:env BOOTSTRAP_USER --password:env BOOTSTRAP_PASSWORD --no-prompt --optimized \
  >/dev/null
"$@" up -d --wait keycloak

echo "Creating $ADMIN and removing the temporary account"
# The script runs inside the container; its own text holds no secret. kcadm.sh reads the bootstrap password from
# KC_CLI_PASSWORD, and the administrator's password reaches Keycloak in JSON on standard input.
"$@" exec -T -e KC_CLI_PASSWORD="$BOOTSTRAP_PASSWORD" -e BOOTSTRAP_USER -e ADMIN -e ADMIN_PASSWORD keycloak bash -s <<'IN_CONTAINER'
set -eu
config=/tmp/kcadm-install.config
trap 'rm -f "$config"' EXIT
kcadm() { /opt/keycloak/bin/kcadm.sh "$@" --config "$config"; }
kcadm config credentials --server http://127.0.0.1:8080/auth --realm master --user "$BOOTSTRAP_USER" >/dev/null
# The master realm holds the administrators: the same protection as the hookferry realm.
kcadm update realms/master -s bruteForceProtected=true -s permanentLockout=false -s failureFactor=5 \
  -s waitIncrementSeconds=60 -s maxFailureWaitSeconds=900 -s maxDeltaTimeSeconds=43200 \
  -s quickLoginCheckMilliSeconds=1000 -s minimumQuickLoginWaitSeconds=60 \
  -s 'passwordPolicy=length(12) and notUsername and maxLength(128)'
printf '{"username":"%s","enabled":true,"requiredActions":["UPDATE_PASSWORD"],"credentials":[{"type":"password","value":"%s","temporary":true}]}' \
  "$ADMIN" "$ADMIN_PASSWORD" | kcadm create users -r master -f - >/dev/null
kcadm add-roles -r master --uusername "$ADMIN" --rolename admin
bootstrap_id=$(kcadm get users -r master -q exact=true -q username="$BOOTSTRAP_USER" --fields id --format csv --noquotes)
kcadm delete "users/$bootstrap_id" -r master
IN_CONTAINER

echo
echo "Keycloak's administrator: $ADMIN"
echo "One-time password (shown only now; Keycloak asks for a new one at the first sign-in): $ADMIN_PASSWORD"
echo "Sign in on http://$("$@" port keycloak 8080)/auth/admin/"
