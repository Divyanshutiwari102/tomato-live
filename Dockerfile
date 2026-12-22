FROM eclipse-temurin:25-jre

WORKDIR /app

# Built artifact produced by: mvn -q package
COPY target/ride-app-0.0.1-SNAPSHOT.jar app.jar

EXPOSE 8080

# Configuration comes entirely from environment variables (see application.yml).
# Example:
#   docker run -e DB_URL=... -e REDIS_HOST=... -e JWT_SECRET=... ride-app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
