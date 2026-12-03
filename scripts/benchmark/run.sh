#!/bin/bash
# Runs an isolated benchmark against local PostgreSQL: dispatch (default) or pool.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/env.sh
case "${1:-dispatch}" in
  dispatch) BENCH_CLASS=DispatchBenchmark ;;
  pool) BENCH_CLASS=PoolLoadBenchmark ;;
  *) echo 'Usage: bash scripts/benchmark/run.sh [dispatch|pool]' >&2; exit 2 ;;
esac
BENCH_DIR=$(mktemp -d "${TMPDIR:-/tmp}/ambience-dispatch.XXXXXX")
trap 'rm -rf "$BENCH_DIR"' EXIT
python3 - "$BENCH_DIR" <<'PY'
import sys, zipfile
with zipfile.ZipFile('worker/target/worker-1.0.0.jar') as archive:
    for name in archive.namelist():
        if name.startswith(('BOOT-INF/lib/', 'BOOT-INF/classes/')) and not name.endswith('/'):
            archive.extract(name, sys.argv[1])
PY
BENCH_CP="$BENCH_DIR/BOOT-INF/classes:$BENCH_DIR/BOOT-INF/lib/*"
javac -cp "$BENCH_CP" -d "$BENCH_DIR" "scripts/benchmark/$BENCH_CLASS.java"
java -cp "$BENCH_DIR:$BENCH_CP" "local.ambience.$BENCH_CLASS"
