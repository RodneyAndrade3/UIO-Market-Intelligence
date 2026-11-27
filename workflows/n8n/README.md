# n8n workflow exports

SCRUM-19 starts a local empty n8n runtime. Add sanitized workflow JSON with the
notification task; no workflow is active or claimed to deliver notifications.

The later business flow consumes addressed RabbitMQ work projected from the
committed Kafka StudyCreated fact, deduplicates event IDs and returns a signed
outcome through MS-01. The separate future MQTT path is MS-10 operational
telemetry only. Never export credentials, session tokens or real recipients.
