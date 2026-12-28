#!/bin/zsh -f
set -eu
umask 077
cd "${0:A:h}"
export PATH="$HOME/.local/bin:$HOME/.bun/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"
folder=$(/usr/bin/osascript -e 'POSIX path of (choose folder with prompt "选择允许 AGY 操作的可信项目目录。仅连接你信任的手机。")')
exec "$HOME/.bun/bin/bun" --no-env-file ./bridge.mjs "$folder" copy
