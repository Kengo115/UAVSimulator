# operator Dockerfile - Multi-stage build
# Stage 1: Build
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

# Copy parent POM and module POMs first for dependency caching
COPY pom.xml ./
COPY common/pom.xml common/
COPY network-manager/pom.xml network-manager/
COPY operator/pom.xml operator/

# Download dependencies (cached layer)
RUN mvn dependency:go-offline -B -pl operator -am || true

# Copy source code
COPY common/src common/src
COPY network-manager/src network-manager/src
COPY operator/src operator/src

# Build all: install parent POM + all modules to local repo,
# then copy runtime dependencies into target/lib
RUN mvn clean install -pl operator -am -DskipTests -B \
    && mvn dependency:copy-dependencies -pl operator -am \
       -DincludeScope=runtime -DoutputDirectory=target/lib -B

# Stage 2: Runtime
FROM eclipse-temurin:21-jre
WORKDIR /app

# Copy operator JAR and dependencies
COPY --from=build /app/operator/target/uav-operator-1.0.0.jar /app/uav-operator.jar
COPY --from=build /app/operator/target/lib /app/lib
# Internal module JARs are compile dependencies, also needed on classpath
COPY --from=build /app/common/target/uav-common-1.0.0.jar /app/lib/uav-common-1.0.0.jar
COPY --from=build /app/network-manager/target/uav-network-manager-1.0.0.jar /app/lib/uav-network-manager-1.0.0.jar

# Copy config directory (topology files)
COPY config/ /app/config/

# Default result/log directories
RUN mkdir -p /app/result /app/log

ENV REDIS_HOST=redis
ENV REDIS_PORT=6379
ENV RESULT_DIR=/app/result
ENV LOG_DIR=/app/log

# Operator runs as interactive CUI
ENTRYPOINT ["java", "-Xms2g", "-Xmx4g", "-cp", "/app/uav-operator.jar:/app/lib/*", "operator.BoundaryController"]
