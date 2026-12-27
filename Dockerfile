FROM node:24-bookworm AS ui
WORKDIR /ui
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /app
COPY pom.xml .
COPY src/main src/main
COPY --from=ui /ui/dist src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=backend /app/target/seatlock.jar .
USER 10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","seatlock.jar"]
