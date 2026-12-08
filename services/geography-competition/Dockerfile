FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace
COPY gradlew ./
COPY gradle ./gradle
COPY settings.gradle build.gradle gradle.lockfile ./
RUN chmod +x gradlew
COPY config ./config
COPY src ./src
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon clean build

FROM eclipse-temurin:25-jre AS runtime-base
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system uio && useradd --system --gid uio uio
WORKDIR /app
USER uio
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/service.jar"]

# CI consumes only the JAR produced by this workflow's successful Java job.
FROM runtime-base AS ci-runtime
COPY .local/ci-artifact/geography-competition.jar /app/service.jar

# Keep the source build as the default target for local/developer builds.
FROM runtime-base AS runtime
COPY --from=build /workspace/build/libs/geography-competition.jar /app/service.jar
