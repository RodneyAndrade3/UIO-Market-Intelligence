FROM eclipse-temurin:25-jre
WORKDIR /app
COPY build/libs/analysis.jar /app/analysis.jar
USER 10001:10001
EXPOSE 8080 9091
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/analysis.jar"]
