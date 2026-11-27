# accounts-access

Independently built Java 25 / Spring Boot 4.2.0 foundation using Gradle 9.2.1.

- `domain/`: plain Java rules, independent of frameworks.
- `application/`: use cases and ports, depends inward on domain.
- `adapters/in/`: transport DTOs and validation mapped to input ports.
- `adapters/out/`: owned persistence and broker implementations of output ports.
- `src/main/resources/db/migration/`: Flyway entry point; append migrations, never edit applied versions.

The layer packages are reserved scaffolding. Only bootstrap, database migration and
Actuator health run in SCRUM-19. There are no account, login or study endpoints,
entities or message relays yet. Domain objects must not become persistence or DTO objects.
The service never imports another service's implementation.

From this directory, with JDK 25: `./gradlew clean build` (Windows: `./gradlew.bat clean build`).
Build the image in isolation: `docker build -t uio/accounts-access:local .`.
Run the complete foundation using the [local guide](../../docs/local-development.md).

Runtime requires `DB_URL`, `DB_USER`, `DB_PASSWORD` with no credential defaults.
The local process applies only its own Flyway migrations before becoming ready.
Only `/actuator/health`, `/actuator/health/readiness` and
`/actuator/health/liveness` are exposed; all are management signals.
