#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Remap compiler diagnostics too. Stripping symbols alone leaves panic paths intact.
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$HOME=/build/home"$'\x1f'"--remap-path-prefix=$PWD=/build/src"$'\x1f'"-Cstrip=symbols"
export CARGO_TARGET_DIR="$PWD/artifacts/mac-build"
cargo build --locked --release --features distribution --manifest-path server-rs/Cargo.toml -j 2 "$@"
"$CARGO_TARGET_DIR/release/tapmyagent" --version
