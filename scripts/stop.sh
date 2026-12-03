#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
# Discover all launched workers even if the configured instance count was reduced.
shopt -s nullglob
pid_files=(.run/worker.pid .run/worker-*.pid .run/backend.pid .run/mock.pid)
for pid_file in "${pid_files[@]}"; do
  [[ -f "$pid_file" ]] || continue
  kill "$(cat "$pid_file")" 2>/dev/null || true
done
for pid_file in "${pid_files[@]}"; do
  [[ -f "$pid_file" ]] || continue
  pid=$(cat "$pid_file")
  for i in {1..25}; do
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
  done
  if kill -0 "$pid" 2>/dev/null; then
    echo "Process $pid is still running; leaving its PID file and database intact."
    exit 1
  fi
  rm "$pid_file"
done
pg_ctl -D .run/pg -m fast stop || true
