#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
mkdir -p artifacts/device/res/raw
cd artifacts/device
printf '%s\n' '[req]' 'distinguished_name=dn' 'prompt=no' 'x509_extensions=ext' '[dn]' 'CN=localhost' '[ext]' 'subjectAltName=IP:127.0.0.1' 'basicConstraints=critical,CA:FALSE' 'extendedKeyUsage=serverAuth' > cert.cnf
/usr/bin/openssl req -config cert.cnf -x509 -newkey rsa:2048 -nodes -days 2 -keyout tls.key -out tls.pem 2>/dev/null
cp tls.pem res/raw/qa_gateway.pem
cd ../..
bash scripts/android.sh --offline -PdeviceQa=true :app:assembleDeviceQa
