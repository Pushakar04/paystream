#!/bin/bash
# Runs ONCE, when the MySQL data volume is first initialised (docker-entrypoint-initdb.d).
# Changing this file later has no effect until you recreate the volume (`make reset`).
#
# For every service it creates:
#   <db>                 the service's private schema (database-per-service, blueprint §8.1)
#   <svc>_migrator       DDL rights on that schema only - used by Flyway at startup
#   <svc>_app            DML rights only (SELECT/INSERT/UPDATE/DELETE) - used by the running app
# A service can never read another service's schema: isolation is enforced by grants,
# not by convention. See ADR-0014.
set -euo pipefail

: "${PAYSTREAM_DB_APP_PASSWORD:?missing}"
: "${PAYSTREAM_DB_MIGRATOR_PASSWORD:?missing}"

create_service_db() {
  local svc="$1" db="$2"
  mysql --protocol=socket -uroot -p"${MYSQL_ROOT_PASSWORD}" <<SQL
CREATE DATABASE IF NOT EXISTS \`${db}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE USER IF NOT EXISTS '${svc}_migrator'@'%' IDENTIFIED BY '${PAYSTREAM_DB_MIGRATOR_PASSWORD}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES
  ON \`${db}\`.* TO '${svc}_migrator'@'%';

CREATE USER IF NOT EXISTS '${svc}_app'@'%' IDENTIFIED BY '${PAYSTREAM_DB_APP_PASSWORD}';
GRANT SELECT, INSERT, UPDATE, DELETE ON \`${db}\`.* TO '${svc}_app'@'%';
SQL
  echo "paystream-init: created ${db} with users ${svc}_migrator, ${svc}_app"
}

create_service_db merchant       merchant_db
create_service_db payment        payment_db
create_service_db authorization  authorization_db
create_service_db ledger         ledger_db
create_service_db notification   notification_db
create_service_db recon          recon_db
create_service_db reporting      reporting_db

mysql --protocol=socket -uroot -p"${MYSQL_ROOT_PASSWORD}" -e "FLUSH PRIVILEGES;"
