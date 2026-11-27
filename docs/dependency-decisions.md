# Dependency decisions for SCRUM-19

Reviewed on 2026-11-27. Dependency resolution and executable local checks are
required before delivery; this document does not certify production readiness.

## Build baseline

- Java 25 LTS, Spring Boot 4.2.0, Gradle 9.2.1. Boot publishes Java 25 and Gradle 9
  compatibility in its [system requirements](https://docs.spring.io/spring-boot/system-requirements.html).
  The [Gradle release](https://docs.gradle.org/9.2.1/release-notes.html) and official
  distribution/wrapper checksums were verified before using the wrapper.
- Both services use the matching Spring Boot BOM for Spring, JDBC, Actuator,
  Flyway and PostgreSQL driver versions. Individual resolved versions are in
  each service's `gradle.lockfile`. No cross-major starter overrides.
- JDBC and Flyway bootstrap the owned stores. Business persistence models,
  Jakarta validation DTOs, Spring Security, gRPC stubs and application broker
  consumers are added only when their own implementation tasks need them.
- React 19.3.1, React DOM 19.3.1 and Vite 8.4.0 were checked against the official
  npm registry and pinned with `package-lock.json`; host/Docker Node is 22.22.2.
- Official PostgreSQL, Kafka, RabbitMQ, n8n, Temurin, Node and Nginx images are
  pinned by tag in Compose/Dockerfiles. Tags can be republished: the local
  verification record captures pulled digests. Immutable deployment image
  promotion and release manifests remain SCRUM-25.

Kafka uses the official [single-node Docker image](https://kafka.apache.org/41/getting-started/docker/).
n8n is a local integration runtime with a persistent volume; see its
[Docker instructions](https://docs.n8n.io/hosting/installation/docker/).
No n8n business workflow or external delivery is configured here.

## Educational reference review

Reference: [JuanGuevara90/microservices](https://github.com/JuanGuevara90/microservices),
reviewed at commit `514debcc7ecb7fabeaa5053df8a1c5eefcb7fd2d`.
It was read for learning; no application source or dependency list was copied.

- Its `order-service/pom.xml` uses Boot 4.1.0, duplicates resilience4j/AOP
  dependencies and explicitly pins a Boot 3.3.0 AOP starter. UIO uses one
  verified Boot 4.2.0 BOM instead of carrying those mixed dependencies.
- Its request records illustrate adapter DTO validation. UIO will keep DTOs
  and Jakarta validation in inbound adapters, while preserving framework-free
  domain rules. No business DTO is needed for SCRUM-19.
- Its RabbitMQ durable exchange/queue declarations are educational. In UIO,
  Kafka carries committed facts and RabbitMQ carries addressed work; an event
  exchange copied from the example would not establish that distinction.
- `OutboxServiceImpl.getPendingEvent()` returns an empty list. Its presence is
  not a working outbox relay. UIO needs atomic transaction writes, durable
  polling, acknowledgement-aware publishing, bounded retries and deduplication
  in the corresponding later task.
- The Compose example includes fixed example passwords, other datastore
  technologies and Keycloak. UIO uses two independent PostgreSQL instances,
  generated ignored credentials and the documented future identity-provider
  boundary. No identity provider or login is introduced in this task.

The only vendored build tooling is the official Gradle wrapper (including its
upstream license headers). The reference does not establish permission to copy
application code; none is copied.
