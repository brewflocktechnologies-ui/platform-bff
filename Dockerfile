# platform-bff: Spring Boot on a JRE, unprivileged, with a health check.
#
# Base images are pinned by digest, so a build next month is the build of today. To move to a newer one, on purpose:
#   docker buildx imagetools inspect eclipse-temurin:25-jre     (and the Maven image), then change the digest below.

# Stage 1: build the jar (the Maven cache is a BuildKit cache mount: it never enters an image layer)
FROM maven:3.9-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS builder
WORKDIR /app
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests package

# Stage 2: runtime image, unprivileged. The JVM sizes itself to the container's memory limit; it exits on an
# OutOfMemoryError, so that the restart policy replaces a JVM that has lost its heap.
FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
LABEL org.opencontainers.image.title="platform-bff" \
      org.opencontainers.image.source="https://github.com/brewflocktechnologies-ui/platform-bff"
WORKDIR /app
COPY --from=builder /app/target/platform-bff-*.jar /app/platform-bff.jar
USER 1001:1001
EXPOSE 8082
# Ready to take traffic (the same endpoint the gateway checks). bash's /dev/tcp: no curl needed, nothing extra installed.
HEALTHCHECK --interval=15s --timeout=5s --start-period=45s --retries=5 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${PORT:-8082} && printf 'GET /actuator/health/readiness HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3 && grep -q '\"status\":\"UP\"' <&3"]
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/platform-bff.jar"]
