#!/bin/bash
set -euo pipefail
umask 027
export LOG_DIR=/tmp/kafka-logs
bash /etc/uio/prepare.sh
test -s /run/uio-private/store.properties
test -s /run/uio-private/client.properties
data=/var/lib/kafka/data/logs
mkdir -p "$data"
if test -f "$data/meta.properties"; then
  grep -qx "cluster.id=$CLUSTER_ID" "$data/meta.properties"
  grep -qx "node.id=$NODE_ID" "$data/meta.properties"
else
  # Never format a recovered or partially populated directory.
  test -z "$(ls -A "$data")"
  /opt/kafka/bin/kafka-storage.sh format -t "$CLUSTER_ID" -c /etc/uio/server.properties
fi
exec /opt/kafka/bin/kafka-server-start.sh /etc/uio/server.properties
