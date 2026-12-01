#!/bin/sh
# Input is the owner's read-only CSI bundle; output is a pod-scoped memory volume.
set -eu
umask 077
source_dir="${UIO_MESSAGING_SOURCE_DIR:-/run/uio-tls}"
target_dir="${UIO_MESSAGING_TARGET_DIR:-/run/uio-messaging}"
fail() { printf '%s\n' 'Messaging store preparation failed' >&2; exit 1; }
for file in "$@"; do
    case "$file" in kafka-truststore.p12|kafka-keystore.p12|rabbitmq-truststore.p12|rabbitmq-keystore.p12) ;; *) fail ;; esac
    input="$source_dir/$file.b64"
    test -f "$input" && test -r "$input" && test -s "$input" || fail
    base64 -d "$input" > "$target_dir/.$file" 2>/dev/null || fail
    test -s "$target_dir/.$file" || fail
    chmod 0440 "$target_dir/.$file"
    mv "$target_dir/.$file" "$target_dir/$file"
done
