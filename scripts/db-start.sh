#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
db_port=$(python3 "$ROOT/scripts/local_config.py" local.postgres-port)
db_user=$(python3 "$ROOT/scripts/local_config.py" spring.datasource.username)
mkdir -p .run
if [[ ! -f .run/pg/PG_VERSION ]]; then initdb -D .run/pg -U "$db_user" -A trust --encoding=UTF8 --no-locale > .run/initdb.log; fi
if ! pg_ctl -D .run/pg status >/dev/null 2>&1; then pg_ctl -D .run/pg -l "$ROOT/.run/postgres.log" -o "-h 127.0.0.1 -p $db_port -c unix_socket_directories='' " start; fi
