#!/bin/bash
# Runs once, when the Postgres volume is empty.
# Every service gets its own schema and its own login, which can see nothing else.
set -euo pipefail

run() { psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" "$@"; }

schema() { # schema, user, password
  run -v schema="$1" -v user="$2" -v pass="$3" <<'SQL'
CREATE USER :"user" WITH PASSWORD :'pass';
CREATE SCHEMA :"schema" AUTHORIZATION :"user";
ALTER USER :"user" SET search_path = :"schema";
SQL
}

run <<'SQL'
REVOKE ALL ON SCHEMA public FROM PUBLIC;
SQL

schema merchant   merchant_app   "$MERCHANT_DB_PASSWORD"
schema payments   payments_app   "$PAYMENTS_DB_PASSWORD"
schema vault      vault_app      "$VAULT_DB_PASSWORD"
schema ledger     ledger_owner   "$LEDGER_OWNER_DB_PASSWORD"
schema webhook    webhook_app    "$WEBHOOK_DB_PASSWORD"
schema settlement settlement_app "$SETTLEMENT_DB_PASSWORD"
schema bank       bank_app       "$BANK_DB_PASSWORD"

# The ledger service runs as ledger_app. Its migrations, run as ledger_owner, grant it only
# SELECT and INSERT on the journal, so the application cannot rewrite history.
run -v pass="$LEDGER_DB_PASSWORD" <<'SQL'
CREATE USER ledger_app WITH PASSWORD :'pass';
GRANT USAGE ON SCHEMA ledger TO ledger_app;
ALTER USER ledger_app SET search_path = ledger;
SQL
