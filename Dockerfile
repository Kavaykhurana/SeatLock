FROM node:24-bookworm AS ui
WORKDIR /ui
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /app
COPY pom.xml .
COPY .mvn/docker-settings.xml /tmp/maven-settings.xml
COPY src/main src/main
COPY --from=ui /ui/dist src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 mvn -s /tmp/maven-settings.xml -B -ntp -DskipTests package
RUN java -Djarmode=tools -jar target/seatlock.jar extract --destination /extracted

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=backend /extracted/ ./
# Favor startup on free shared CPU. Override for sustained throughput workloads.
ENV JDK_JAVA_OPTIONS="-XX:TieredStopAtLevel=1"
USER 10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","seatlock.jar"]
