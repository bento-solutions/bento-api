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
# Health checks use curl, installed below: the base image has neither curl nor wget (a missing wget
# took the API down on 2026-12-14).
# Java 25, not 21: since Java 24 a virtual thread blocked in or on `synchronized` no longer pins its
# carrier thread (JEP 491). On 21 that pinning froze every request on 2026-12-13. The code is still
# compiled to Java 21 bytecode (<release> in pom.xml), so local Java 21 builds keep working.
# Not the maven image: its 3.9 tag stopped at Java 25.0.4.1, whose time-zone rules are out of date.
FROM eclipse-temurin:25-jre-noble

WORKDIR /app

# Morocco went back to GMT for good on 2026-09-20. Time-zone rules older than 2026c still say GMT+1,
# which runs reminders and WhatsApp business hours an hour early, so such a Java does not ship.
RUN v=$(java -XshowSettings:locale -version 2>&1 | sed -n 's/.*tzdata version = //p'); \
    expr "$v" ">=" 2026c > /dev/null || { echo "Java's time-zone rules are ${v:-unknown}; 2026c or later is needed"; exit 1; }

RUN apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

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
