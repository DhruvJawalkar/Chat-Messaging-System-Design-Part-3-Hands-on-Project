FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build

# Copy parent and child POMs — changes here invalidate the dependency cache
COPY pom.xml .
COPY chat-service/pom.xml chat-service/pom.xml
COPY history-consumer/pom.xml history-consumer/pom.xml
COPY presence-service/pom.xml presence-service/pom.xml

# Download dependencies for chat-service (and parent) before copying source
RUN mvn dependency:go-offline -pl chat-service -am -q

# Copy source and build
COPY chat-service/src chat-service/src
RUN mvn package -pl chat-service -am -DskipTests -q

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY --from=builder /build/chat-service/target/*.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
