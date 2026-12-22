# --- Build stage ---
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
RUN mvn -q dependency:go-offline
COPY src ./src
RUN mvn -q clean package -DskipTests

# --- Runtime stage ---
FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
RUN addgroup yowyob && adduser yowyob --ingroup yowyob
USER yowyob:yowyob
COPY --from=builder /app/target/*.jar app.jar
ENV GATEWAY_PORT=8090
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "app.jar"]
