#!/bin/bash
set -euo pipefail
umask 027
for file in keystore.p12 truststore.p12; do
  test -s "/run/uio-private/$file.b64"
  prepared=$(mktemp /run/uio-broker/store.XXXXXX)
  base64 -d "/run/uio-private/$file.b64" > "$prepared"
  test -s "$prepared"
  chmod 0440 "$prepared"
  # A container restart retains the pod's memory emptyDir and its read-only files.
  mv -f "$prepared" "/run/uio-broker/$file"
done
