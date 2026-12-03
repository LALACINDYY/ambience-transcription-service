#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
python3 "$ROOT/scripts/verify_recovery.py"
