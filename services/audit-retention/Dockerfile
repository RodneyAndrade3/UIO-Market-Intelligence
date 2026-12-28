# Run services/studies/gradlew -p services/audit-retention clean check installDist first.
FROM eclipse-temurin:25-jre@sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa
WORKDIR /app
COPY build/install/audit-retention/lib/ /app/lib/
USER 10001:10001
EXPOSE 9091
HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=3 CMD ["java","-cp","/app/lib/*","ec.uio.audit.runtime.Readiness"]
ENTRYPOINT ["java","-Duser.home=/tmp","-XX:MaxRAMPercentage=65.0","-cp","/app/lib/*","ec.uio.audit.runtime.AuditServer"]
