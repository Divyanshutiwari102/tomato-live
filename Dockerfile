# Multi-stage build: stage 1 compiles the jar, stage 2 runs it.
# target/ is not in git; the image builds the artifact itself.

# ---- Stage 1: build ----
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
# Download dependencies first (cached layer when pom unchanged).
RUN mvn -q -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

# ---- Stage 2: run ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/ride-app-0.0.1-SNAPSHOT.jar app.jar

EXPOSE 8080

# Configuration comes entirely from environment variables (see application.yml).
# Required: DB_URL, DB_USERNAME, DB_PASSWORD, REDIS_HOST, REDIS_PORT, JWT_SECRET.
# Optional: PORT (default 8080), ADMIN_EMAIL, ADMIN_PASSWORD, EVAL_HOOKS_ENABLED,
# PAYMENT_WEBHOOK_SECRET.
ENTRYPOINT ["java", \
  "-Xmx384m", \
  "-XX:MaxRAMPercentage=75.0", \
  "-XX:+UseSerialGC", \
  "-Djava.security.egd=file:/dev/./urandom", \
  "-jar", "/app/app.jar"]
