#!/bin/bash
# Compare verified, unpacked payloads. Never register or boot out a launchd service.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ $# == 2 && $1 != "$2" ]] || { echo "Usage: $0 OLD.pkg NEW.pkg" >&2; exit 2; }
umask 077
work=$(mktemp -d /private/tmp/tma-pkg.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
expand() {
    local file="$1" dest="$2" digest
    [[ -f "$file" && "$file" == *-internal.pkg ]]
    digest=$(shasum -a 256 "$file" | awk '{print $1}')
    [[ "$digest" == "$(awk 'NR==1 {print $1}' "$file.sha256")" ]]
    pkgutil --expand-full "$file" "$dest"
    codesign --verify --strict "$dest/Payload/tapmyagent"
}
expand "$1" "$work/old"
expand "$2" "$work/new"
export TMA_OLD_PAYLOAD="$work/old/Payload/tapmyagent"
export TMA_NEW_PAYLOAD="$work/new/Payload/tapmyagent"
"$TMA_OLD_PAYLOAD" --version
"$TMA_NEW_PAYLOAD" --version
if cmp -s "$TMA_OLD_PAYLOAD" "$TMA_NEW_PAYLOAD"; then exit 1; fi
python3 tests/distribution.py "$TMA_NEW_PAYLOAD"
cargo test --locked --offline --manifest-path server-rs/Cargo.toml --features distribution \
    cli::tests::setup_upgrade_and_rollback_preserve_state_and_reject_clobber -- --exact
