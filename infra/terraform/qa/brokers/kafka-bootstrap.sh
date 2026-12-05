#!/bin/bash
# Run explicitly inside kafka-0-0 after all three members are ready.
set -euo pipefail
export LOG_DIR=/tmp/kafka-logs
bin=/opt/kafka/bin
case "${UIO_BROKER_EC2_DNS:-0}" in
  0) endpoint=kafka-0-0.kafka.uio-qa-messaging.svc.cluster.local:9093 ;;
  1) endpoint=kafka-0.messaging.qa.internal:9093 ;;
  *) exit 2 ;;
esac
properties=/run/uio-private/client.properties
topic=uio.qa.studies.StudyCreated.v1
"$bin/kafka-topics.sh" --bootstrap-server "$endpoint" --command-config "$properties" --create --if-not-exists \
  --topic "$topic" --partitions 3 --replication-factor 3 --config min.insync.replicas=2
description=$("$bin/kafka-topics.sh" --bootstrap-server "$endpoint" --command-config "$properties" --describe --topic "$topic")
printf '%s\n' "$description" | grep -Eq 'PartitionCount:[[:space:]]*3[[:space:]]+ReplicationFactor:[[:space:]]*3[[:space:]]'
printf '%s\n' "$description" | grep -q 'min.insync.replicas=2'
test "$(printf '%s\n' "$description" | grep -Ec 'Replicas:[[:space:]]*[0-9]+,[0-9]+,[0-9]+[[:space:]]+Isr:[[:space:]]*[0-9]+,[0-9]+,[0-9]+')" = 3
"$bin/kafka-acls.sh" --bootstrap-server "$endpoint" --command-config "$properties" --add \
  --allow-principal User:uio-qa-studies --topic "$topic" --resource-pattern-type literal \
  --operation Create --operation Describe --operation DescribeConfigs --operation Write --operation Read
"$bin/kafka-acls.sh" --bootstrap-server "$endpoint" --command-config "$properties" --add \
  --allow-principal User:uio-qa-studies --group uio.qa.study-registration.v1 --resource-pattern-type literal --operation Read
