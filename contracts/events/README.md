# Kafka fact schemas

`studies/v1/StudyCreated.schema.json` defines the envelope represented by MS-02's
transactional outbox columns and JSON payload. Event identity, environment,
aggregate/version, correlation and occurrence time are durable before delivery.
No event is published yet; Kafka/RabbitMQ publication belongs to SCRUM-23.
