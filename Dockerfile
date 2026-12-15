# Stage 1: build the jar
FROM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

# Stage 2: runtime image, unprivileged. The JVM sizes itself to the container's memory limit.
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=builder /app/target/platform-bff-*.jar /app/platform-bff.jar
USER 1001:1001
EXPOSE 8082
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/platform-bff.jar"]
