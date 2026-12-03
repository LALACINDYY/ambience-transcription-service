#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
mvn -Dmaven.repo.local="$ROOT/.tools/m2" -B package "$@"
