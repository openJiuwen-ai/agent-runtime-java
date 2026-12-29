FROM eclipse-temurin:17-jre
WORKDIR /app
COPY target/agent-service-cron-verify-*.jar /app/app.jar
EXPOSE 18080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
