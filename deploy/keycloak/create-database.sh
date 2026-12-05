#!/bin/sh
# Creates Keycloak's database and login role, or brings an existing role's password up to date (M1-2). The auth
# profile's keycloak-database service runs it before every start of Keycloak, so a new install and an existing
# PostgreSQL volume both get the database: the init script in deploy/postgres/init runs only on a new volume.
#
# keycloak_svc owns hookferry_keycloak and nothing else, and no other role may connect to it. The password never
# passes through the shell or through SQL text built here: psql reads it from the environment (\getenv) and quotes it
# as a SQL literal itself (:'name'). The heredoc is quoted, so the shell expands nothing inside it.
set -eu

if [ -z "${KEYCLOAK_DB_PASSWORD:-}" ]; then
  echo "KEYCLOAK_DB_PASSWORD is empty: set it in deploy/.env (README.md, \"Keycloak\")" >&2
  exit 1
fi

psql --no-psqlrc --set=ON_ERROR_STOP=1 --quiet --host=postgres --username=postgres --dbname=postgres <<'SQL'
\getenv keycloak_password KEYCLOAK_DB_PASSWORD

SELECT 'CREATE ROLE keycloak_svc LOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'keycloak_svc') \gexec
ALTER ROLE keycloak_svc LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'keycloak_password';

SELECT 'CREATE DATABASE hookferry_keycloak OWNER keycloak_svc'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'hookferry_keycloak') \gexec

-- As for the services' databases: only the owner may connect.
REVOKE CONNECT, TEMPORARY ON DATABASE hookferry_keycloak FROM PUBLIC;
SQL
echo "hookferry_keycloak is ready for keycloak_svc"
