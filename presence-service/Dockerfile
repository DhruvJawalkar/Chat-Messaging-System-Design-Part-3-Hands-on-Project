FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build

COPY pom.xml .
COPY chat-service/pom.xml chat-service/pom.xml
COPY history-consumer/pom.xml history-consumer/pom.xml
COPY presence-service/pom.xml presence-service/pom.xml

RUN mvn dependency:go-offline -pl presence-service -am -q

COPY presence-service/src presence-service/src
RUN mvn package -pl presence-service -am -DskipTests -q

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY --from=builder /build/presence-service/target/*.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
