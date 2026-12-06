# Dependency decisions for SCRUM-19

Dependency resolution and executable local checks are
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

## Shared CI dependency preparation for SCRUM-25

The dev Service CI run 47251811538 failed in Foundation, notifications and
REST/gRPC before their tests started: parallel Gradle builds repeatedly received
Maven Central HTTP 429 while resolving plugin classpaths. Retrying each build
did not eliminate the concurrent downloads. The Java unit jobs and image builds
succeeded in the same run.

`dependencies` now resolves the selected consumers' strictly locked artifacts
sequentially, including Checkstyle, test dependencies, protoc and the gRPC
generator. Integration consumers require both services; delivery alone requires
Studies. Frontend, broker, infrastructure and documentation-only changes do not
start this preparation unless a Java consumer is selected. QA and main retain
the complete selection.

The job publishes only `caches/modules-2` and `wrapper/dists`, excluding lock
files and `gc.properties`, as a one-day artifact. Credentials, Gradle user
properties, init scripts, compiled classes and test results are excluded. Every
Java consumer downloads that artifact from the same workflow, restores it and
uses Gradle `--offline`. Compilation, lint, unit tests and real integration
scenarios still execute in their own jobs. An incomplete snapshot fails rather
than silently starting more downloads. The result gate requires dependency
preparation to succeed when selected. Existing bounded HTTP 429 retries apply
only to dependency resolution, including the preparation task; actual test,
compiler and lint failures remain fatal.

Run 47254039637 confirmed that serialization alone was insufficient: Central
still returned HTTP 429 during all three preparation attempts. CI now uses the
[Google Cloud hosted Maven Central mirror](https://docs.cloud.google.com/docs/buildpacks/java#google_cloud_hosted_maven_central_mirror)
for Central artifacts, including transitive Gradle plugin dependencies. The
Gradle Plugin Portal is restricted to plugin marker modules; its transitive
artifacts cannot silently redirect back to the blocked Central endpoint. Both
preparation and offline consumers explicitly apply the same initialization
script, preserving the repository identity used in Gradle's metadata cache.
Local build repositories, dependency versions and lockfiles are unchanged.

Gradle documents the relocatable dependency cache and the files to omit in its
[dependency caching guide](https://docs.gradle.org/current/userguide/dependency_caching.html).
The cache reduces external requests; preparation can still fail if its public
repositories remain unavailable beyond the bounded retries, or a pinned
artifact has not yet reached the mirror. Tests and static analysis stay fatal.
