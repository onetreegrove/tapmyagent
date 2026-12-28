#!/bin/zsh -f
set -eu
umask 077
exec /opt/homebrew/bin/python3.13 -I "${0:A:h}/manage.py" desktop
