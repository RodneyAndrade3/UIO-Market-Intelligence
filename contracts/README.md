# Versioned contracts

Reserve `protobuf/` for typed internal gRPC calls, `events/` for committed Kafka
facts and `commands/` for addressed RabbitMQ work. `fixtures/` contains only
explicitly synthetic contract/connector test data. No business contract is
implemented by SCRUM-19. Never share persistence entities across services.

See the [module plan](../docs/module-plan.md) for ownership and transport roles.
