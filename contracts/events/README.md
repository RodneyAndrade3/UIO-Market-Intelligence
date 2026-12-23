# Kafka fact schemas

`studies/v1/StudyCreated.schema.json` defines the envelope represented by MS-02's
transactional outbox columns and JSON payload. Event identity, environment,
aggregate/version, correlation and occurrence time are durable before delivery.
MS-02 publishes this envelope to `uio.<environment>.studies.StudyCreated.v1`,
keyed by aggregate UUID, after the owner transaction commits. It preserves the
original outbox values and sets `published_at` only after Kafka acknowledges
with `acks=all`. Producer idempotence does not deduplicate a new relay attempt
after a lost acknowledgement or restart. Delivery is at least once.

The MS-02 notification projection uses group
`uio.<environment>.study-registration.v1`. Its transport inbox identifies
`(topic, partition, offset)` and retains raw invalid records. A business receipt
uniquely identifies `(environment, eventId)`; its JSONB content must match on
replay. Receipt, one addressed command and processed inbox state commit together.
Kafka offsets advance only after this commit or durable terminal quarantine.
Pending inbox processing resumes from SQL even after a rebalance or restart.
Wrong environments, invalid versions/payloads, conflicting event identities and
projection failures exhaust the same persisted retry budget and become FAILED.
