#!/bin/sh
set -eu
umask 077
for file in ca.crt tls.crt tls.key peer-ca.crt peer.crt peer.key cookie users.json; do
  test -s "/run/uio-private/$file"
done
if test -f /var/lib/rabbitmq/.erlang.cookie; then
  cmp -s /run/uio-private/cookie /var/lib/rabbitmq/.erlang.cookie
else
  # A recovered data root must retain its matching identity, never silently reset it.
  test ! -d /var/lib/rabbitmq/mnesia
  cp /run/uio-private/cookie /var/lib/rabbitmq/.erlang.cookie
fi
chmod 0600 /var/lib/rabbitmq/.erlang.cookie
exec rabbitmq-server
