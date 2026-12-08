# ---- build ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package && cp target/reconciliation-lens-*.jar /app.jar

# ---- run ----
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --home /data recon && mkdir -p /data && chown recon /data
COPY --from=build /app.jar /opt/recon/app.jar
USER recon
WORKDIR /data
ENV RECON_WORK_DIR=/data \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
VOLUME ["/data"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s \
  CMD wget -qO- http://localhost:8080/actuator/health/liveness >/dev/null 2>&1 || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /opt/recon/app.jar --recon.work-dir=$RECON_WORK_DIR \"$@\"", "--"]
