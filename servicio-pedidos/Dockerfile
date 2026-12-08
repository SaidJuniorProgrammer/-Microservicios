# Contexto de build: raiz del repositorio (docker-compose.yml), porque el cliente gRPC
# se genera desde el contrato compartido proto/logistica.proto.
# Builder basado en glibc (no alpine): protoc y protoc-gen-grpc-java son binarios glibc.
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app/servicio-pedidos
COPY servicio-pedidos/pom.xml .
RUN mvn dependency:go-offline -B || true
COPY proto /app/proto
COPY servicio-pedidos/src ./src
RUN mvn clean package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /app/servicio-pedidos/target/*.jar app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
