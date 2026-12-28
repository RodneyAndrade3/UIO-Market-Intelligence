# Build the locked and tested JAR with scripts/test_reports_database.py first.
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY build/libs/reports.jar /app/reports.jar
USER 10001:10001
EXPOSE 9091
ENTRYPOINT ["java","-Djava.awt.headless=true","-Duser.home=/tmp","-XX:MaxRAMPercentage=75.0","-jar","/app/reports.jar"]
