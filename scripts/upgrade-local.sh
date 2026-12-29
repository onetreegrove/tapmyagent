#!/bin/bash
# Upgrade an already running local installation. Preserve the launch mode and registry.
set -euo pipefail
if [[ "$0" != update ]]; then cd "$(dirname "$0")/.."; fi
cli="$HOME/.local/bin/tapmyagent"
candidate="${1:-$PWD/server-rs/target/release/tapmyagent}"
[[ "$candidate" == /* && -f "$candidate" && -x "$candidate" && ! -L "$candidate" ]]
if cmp -s "$cli" "$candidate"; then
    "$cli" doctor
    exit
fi
before=$("$cli" status)
grep -q '网关已运行' <<<"$before" || { echo "网关未运行，取消更新" >&2; exit 1; }
pending=$("$cli" agy-pending)
[[ -z "$pending" ]] || { echo "还有待确认的 AGY 消息，取消更新" >&2; exit 1; }
if [[ "$0" == update ]]; then "$cli" update-idle; fi
switched=0
recover() {
    trap - EXIT
    if (( switched )); then
        echo "候选服务验证失败，正在恢复上一版本" >&2
        "$cli" stop && "$cli" rollback || exit 2
    fi
    "$cli" start && "$cli" doctor
    exit 1
}
"$cli" stop
trap recover EXIT
"$cli" upgrade "$candidate"
switched=1
"$cli" start
cmp "$cli" "$candidate"
"$cli" doctor
if grep -q '续聊 已连接' <<<"$before"; then
    for ((i=0;i<30;i++)); do
        status=$("$cli" status)
        if grep -q '续聊 已连接' <<<"$status"; then break; fi
        sleep 1
    done
    grep -q '续聊 已连接' <<<"$status"
fi
trap - EXIT
"$cli" --version
