FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B clean package

FROM eclipse-temurin:21-jre
COPY --from=build /app/target/minidocdb.jar /app.jar
ENV DATA_DIR=/data PORT=8080
VOLUME /data
EXPOSE 8080
CMD ["java", "-cp", "/app.jar", "com.minidocdb.server.Server"]
