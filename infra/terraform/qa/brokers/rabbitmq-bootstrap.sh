#!/bin/sh
# Run explicitly in rabbitmq-0-0 after owner users have been imported on boot.
set -eu
rabbitmqctl await_online_nodes 3 --timeout 90
rabbitmqctl import_definitions /etc/uio-bootstrap/definitions.json
for queue in uio.qa.n8n.study-registration.v1 uio.qa.n8n.study-registration.v1.failed; do
  status=$(rabbitmq-queues quorum_status --vhost uio-qa "$queue")
  for index in 0 1 2; do
    case "${UIO_BROKER_EC2_DNS:-0}" in
      0) node="rabbit@rabbitmq-$index-0.rabbitmq-members.uio-qa-messaging.svc.cluster.local" ;;
      1) node="rabbit@rabbitmq-$index.messaging.qa.internal" ;;
      *) exit 2 ;;
    esac
    printf '%s\n' "$status" | grep -Fq "$node"
  done
done
