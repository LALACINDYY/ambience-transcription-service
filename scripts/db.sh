#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
export DB_URL="$(python3 "$ROOT/scripts/local_config.py" spring.datasource.url)"
export DB_USER="$(python3 "$ROOT/scripts/local_config.py" spring.datasource.username)"
export DB_PASSWORD="$(python3 "$ROOT/scripts/local_config.py" spring.datasource.password)"
driver=$(find "$ROOT/.tools/m2/org/postgresql/postgresql" -name 'postgresql-*.jar' | head -1)
java -cp "$driver" "$ROOT/scripts/Db.java" "$@"
