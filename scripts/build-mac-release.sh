#!/bin/bash
# Build thin binaries from the same checkout, including on Apple Silicon.
set -euo pipefail
cd "$(dirname "$0")/.."
export CARGO_TARGET_DIR="$PWD/artifacts/mac-build"
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$HOME=/build/home"$'\x1f'"--remap-path-prefix=$PWD=/build/src"$'\x1f'"-Cstrip=symbols"
for target in aarch64-apple-darwin x86_64-apple-darwin; do
    cargo build --manifest-path gateway/Cargo.toml --locked --release --target "$target" "$@"
    xcrun lipo -archs "$CARGO_TARGET_DIR/$target/release/tapmyagent"
done
