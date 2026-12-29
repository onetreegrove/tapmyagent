#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export TAPMYAGENT_TEST_BACKEND=rust
case "${1:-integration}" in
  integration) exec bash ../scripts/test.sh integration ;;
  desktop) exec bash ../scripts/test.sh desktop ;;
  *) echo "usage: bash server-rs/test.sh [integration|desktop]" >&2; exit 2;;
esac
