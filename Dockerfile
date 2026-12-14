# Build stage
FROM maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /build

COPY pom.xml .
COPY src ./src
COPY maven-settings.xml /root/.m2/settings.xml

RUN mvn clean package -DskipTests \
    -s /root/.m2/settings.xml \
    -Dmaven.wagon.http.ssl.insecure=true \
    -Dmaven.wagon.http.ssl.allowall=true \
    -Dmaven.wagon.http.ssl.ignore.validity.dates=true

# Runtime stage
# Health checks use curl: the Java 25 image has no wget (it took the API down on 2026-12-14).
# Java 25, not 21: since Java 24 a virtual thread blocked in or on `synchronized` no longer pins its
# carrier thread (JEP 491). On 21 that pinning froze every request on 2026-12-13. The code is still
# compiled to Java 21 bytecode (<release> in pom.xml), so local Java 21 builds keep working.
FROM maven:3.9-eclipse-temurin-25

WORKDIR /app

RUN groupadd -g 1001 appgroup && \
    useradd -m -u 1001 -g appgroup appuser

COPY --from=builder /build/target/*.jar app.jar

RUN mkdir -p /data/uploads && \
    chown -R appuser:appgroup /data/uploads && \
    chown -R appuser:appgroup /app

USER appuser

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=40s --retries=3 \
    CMD curl -fsS -o /dev/null --max-time 4 http://localhost:8080/api/v1/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
