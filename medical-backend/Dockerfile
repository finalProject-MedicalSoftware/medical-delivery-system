# Build the Spring Boot application with the project wrapper.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
# Cache /root/.m2: unduhan yang sudah selesai tetap dipakai walau build gagal karena jaringan putus.
RUN --mount=type=cache,target=/root/.m2 mvn -B -Daether.connector.http.retryHandler.count=6 -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 10001 --create-home appuser
COPY --from=build /workspace/target/*.jar /app/app.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
