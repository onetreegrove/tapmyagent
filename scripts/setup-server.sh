#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
cargo build --release --locked --manifest-path server-rs/Cargo.toml
args=(setup)
if [[ -f server/config.local.json ]]; then args+=(server/config.local.json); fi
exec server-rs/target/release/tapmyagent "${args[@]}"
