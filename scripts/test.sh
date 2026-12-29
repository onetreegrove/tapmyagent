#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
cd "$ROOT"
backend="${TAPMYAGENT_TEST_BACKEND:-rust}"
case "$backend" in
  rust|reference) ;;
  *) echo "TAPMYAGENT_TEST_BACKEND must be rust or reference" >&2; exit 2 ;;
esac
export TAPMYAGENT_TEST_BACKEND="$backend"
server_tests() {
    if [[ "$backend" == rust ]]; then
        cargo test --locked --manifest-path server-rs/Cargo.toml
    else
        (cd server && bun --no-env-file test && python3.13 -B -m unittest discover -s tests)
    fi
}
case "${1:-unit}" in
  unit) server_tests; ./scripts/android.sh --offline :app:testDebugUnitTest ;;
  server) server_tests ;;
  android) ./scripts/android.sh --offline :app:testDebugUnitTest ;;
  integration|desktop)
    if [[ "$backend" == rust ]]; then cargo build --locked --manifest-path server-rs/Cargo.toml; fi
    mode=write
    if [[ "$1" == desktop ]]; then mode=read; fi
    bun --no-env-file "tests/integration/$mode-integration.ts" ;;
  *) echo "Usage: $0 [unit|server|android|integration|desktop]" >&2; exit 2 ;;
esac
