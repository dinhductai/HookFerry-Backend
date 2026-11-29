#!/bin/sh
# Creates one database and one login role per service; each role owns only its own database.
#
# The postgres image runs this once, when the data volume is first initialised. Changing it, or the
# passwords in deploy/.env, has no effect on an existing volume.
#
# Passwords never pass through the shell or through SQL text built here: psql reads them from the
# environment (\getenv) and quotes them as SQL literals itself (:'name'). The heredoc is quoted, so
# the shell expands nothing inside it.
set -eu

: "${MANAGEMENT_DB_PASSWORD:?}" "${INGESTION_DB_PASSWORD:?}" "${DELIVERY_DB_PASSWORD:?}"

psql --no-psqlrc --set=ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<'SQL'
\getenv management_password MANAGEMENT_DB_PASSWORD
\getenv ingestion_password INGESTION_DB_PASSWORD
\getenv delivery_password DELIVERY_DB_PASSWORD

CREATE ROLE management_svc LOGIN PASSWORD :'management_password';
CREATE ROLE ingestion_svc LOGIN PASSWORD :'ingestion_password';
CREATE ROLE delivery_svc LOGIN PASSWORD :'delivery_password';

CREATE DATABASE hookferry_management OWNER management_svc;
CREATE DATABASE hookferry_ingestion OWNER ingestion_svc;
CREATE DATABASE hookferry_delivery OWNER delivery_svc;

-- By default every role may connect to every database. Only each owner may now connect to its own,
-- and no service role may open the maintenance database.
REVOKE CONNECT, TEMPORARY ON DATABASE hookferry_management FROM PUBLIC;
REVOKE CONNECT, TEMPORARY ON DATABASE hookferry_ingestion FROM PUBLIC;
REVOKE CONNECT, TEMPORARY ON DATABASE hookferry_delivery FROM PUBLIC;
REVOKE CONNECT, TEMPORARY ON DATABASE postgres FROM PUBLIC;
SQL
