# Versioned contracts

Reserve `protobuf/` for typed internal gRPC calls, `events/` for committed Kafka
facts and `commands/` for addressed RabbitMQ work. `fixtures/` contains only
explicitly synthetic contract/connector test data. No business contract is
implemented by SCRUM-19. SCRUM-22 adds CreateStudy v1, its REST OpenAPI contract,
synthetic scope reference and StudyCreated outbox schema. Never share persistence
entities across services.

SCRUM-21 defines the [study authorization contract v1](authorization/v1/README.md)
and its executable policy in MS-01, without adding subsequent service endpoints.

See the [module plan](../docs/module-plan.md) for ownership and transport roles.
