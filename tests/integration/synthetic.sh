#!/bin/bash
# Both backends use the same isolated desktop and an ephemeral loopback identity.
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
dir=$(mktemp -d /tmp/tma-int.XXXXXXXX)
trap 'rm -rf "$dir"' EXIT
printf '%s\n' '[req]' 'distinguished_name=dn' 'prompt=no' 'x509_extensions=ext' '[dn]' 'CN=localhost' '[ext]' 'subjectAltName=IP:127.0.0.1' 'basicConstraints=critical,CA:FALSE' 'extendedKeyUsage=serverAuth' > "$dir/cert.cnf"
openssl req -config "$dir/cert.cnf" -x509 -newkey rsa:2048 -nodes -days 1 -keyout "$dir/tls.key" -out "$dir/tls.pem" 2>/dev/null
export TMA_TEST_TLS="$dir"
for backend in rust reference; do
    echo "Testing $backend"
    TAPMYAGENT_TEST_BACKEND="$backend" bash scripts/test.sh integration
done
