# network-manager Dockerfile - Multi-stage build
# Stage 1: Build (common + network-manager only)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Copy parent POM and module POMs first for dependency caching
COPY pom.xml ./
COPY common/pom.xml common/
COPY network-manager/pom.xml network-manager/
# operator POM needed for reactor but not compiled
COPY operator/pom.xml operator/

# Download dependencies (cached layer)
RUN mvn dependency:go-offline -B -pl network-manager -am || true

# Copy source code (common + network-manager only)
COPY common/src common/src
COPY network-manager/src network-manager/src

# Build all: install parent POM + common + network-manager to local repo,
# then copy runtime dependencies into target/lib
RUN mvn clean install -pl common,network-manager -am -DskipTests -B \
    && mvn dependency:copy-dependencies -pl network-manager -am \
       -DincludeScope=runtime -DoutputDirectory=target/lib -B

# Stage 2: Runtime
FROM eclipse-temurin:21-jre
WORKDIR /app

# Copy network-manager JAR and dependencies
COPY --from=build /app/network-manager/target/uav-network-manager-1.0.0.jar /app/uav-network-manager.jar
COPY --from=build /app/network-manager/target/lib /app/lib
# common JAR is an internal module dependency, also needed on classpath
COPY --from=build /app/common/target/uav-common-1.0.0.jar /app/lib/uav-common-1.0.0.jar

# Default result/log directories
RUN mkdir -p /app/result /app/log

ENV REDIS_HOST=redis
ENV REDIS_PORT=6379
ENV RESULT_DIR=/app/result
ENV LOG_DIR=/app/log
ENV WORKER_COUNT=4

# Entry point: network-manager (FlightScheduler + AsyncUAVWorker×N threads)
ENTRYPOINT ["java", "-Xms2g", "-Xmx4g", "-cp", "/app/uav-network-manager.jar:/app/lib/*", "network_manager.worker.AsyncUAVWorker"]
