#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
cd "$ROOT"
server_tests() {
    (cd "$ROOT/server" && bun --no-env-file test && python3.13 -B -m unittest discover -s tests)
}
case "${1:-unit}" in
  unit) server_tests; ./scripts/android.sh --offline :app:testDebugUnitTest ;;
  server) server_tests ;;
  android) ./scripts/android.sh --offline :app:testDebugUnitTest ;;
  integration) bun --no-env-file tests/integration/write-integration.ts ;;
  desktop) bun --no-env-file tests/integration/read-integration.ts ;;
  *) echo "Usage: $0 [unit|server|android|integration|desktop]" >&2; exit 2 ;;
esac
