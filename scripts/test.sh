#!/bin/bash
# Run fast isolated tests, or include real PostgreSQL/HTTP integration tests explicitly.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
case "${1:-unit}" in
  unit) unset TEST_DATABASE ;;
  all) export TEST_DATABASE=true ;;
  *) echo "Usage: ./scripts/test.sh [unit|all]" >&2; exit 2 ;;
esac
mvn -B -Dmaven.repo.local="$ROOT/.tools/m2" clean verify
