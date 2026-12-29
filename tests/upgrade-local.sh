#!/bin/bash
# Exercise the upgrade wrapper without stopping the user's launch agent.
set -euo pipefail
cd "$(dirname "$0")/.."
export HOME
HOME=$(mktemp -d /private/tmp/tma-upgrade.XXXXXXXX)
trap 'rm -rf "$HOME"' EXIT
mkdir -p "$HOME/.local/bin"
cli="$HOME/.local/bin/tapmyagent"
cat > "$cli" <<'STUB'
#!/bin/bash
set -eu
echo "$1" >> "$HOME/actions"
case "$1" in
    status) echo "网关已运行" ;;
    agy-pending) echo "${PENDING:-}" ;;
    update-idle) [[ -z "${BUSY:-}" ]] ;;
    upgrade) cp "$0" "$HOME/old"; cp "$2" "$0.new"; mv "$0.new" "$0" ;;
    rollback) mv "$HOME/old" "$0" ;;
    doctor) if [[ -n "${FAIL:-}" ]] && grep -qx "# candidate" "$0"; then exit 1; fi ;;
esac
STUB
chmod 700 "$cli"
cp "$cli" "$HOME/candidate"
echo '# candidate' >> "$HOME/candidate"
if BUSY=yes bash -c "$(cat scripts/upgrade-local.sh)" update "$HOME/candidate"; then exit 1; fi
grep -qx update-idle "$HOME/actions"
if PENDING=yes bash scripts/upgrade-local.sh "$HOME/candidate"; then exit 1; fi
! grep -qx stop "$HOME/actions" || exit 1
if FAIL=yes bash -c "$(cat scripts/upgrade-local.sh)" update "$HOME/candidate"; then exit 1; fi
grep -qx rollback "$HOME/actions"
! grep -qx "# candidate" "$cli" || exit 1
bash scripts/upgrade-local.sh "$HOME/candidate"
cmp "$cli" "$HOME/candidate"
echo 'Upgrade, pending-delivery guard and rollback OK'
