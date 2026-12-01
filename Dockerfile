# syntax=docker/dockerfile:1
# Two stages: build the jar with the Maven wrapper, then run it on a JRE. `docker compose up --build` uses this file.

FROM eclipse-temurin:25-jdk AS build
# mvnw downloads Maven's .zip when unzip is installed and its .tar.gz when it isn't. The image has no unzip, so
# install it: every environment then downloads the same file, and the checksum pinned in
# .mvn/wrapper/maven-wrapper.properties can verify it.
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/ src/
# The cache mount keeps ~/.m2 (Maven itself and all dependencies) between builds, so a rebuild only recompiles.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -ntp -DskipTests package && cp target/ledgercore.jar /ledgercore.jar

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 --no-create-home ledger
COPY --from=build /ledgercore.jar /app/ledgercore.jar
USER ledger
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/ledgercore.jar"]
