# syntax=docker/dockerfile:1
# The management-service image. Build it from the repository root:
#   docker build -f management-service/Dockerfile -t hookferry-management:local .
# Images are pinned to a version tag and its multi-platform index digest (amd64, arm64). To update one, resolve the
# new tag's digest (docker buildx imagetools inspect <image>:<tag>) and replace both.

FROM eclipse-temurin:21.0.13.1_2-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS build
WORKDIR /workspace
# Maven reads every module's POM, even with -pl, so all six are copied; only the sources this service needs follow.
COPY mvnw pom.xml ./
COPY .mvn/ .mvn/
COPY contracts/pom.xml contracts/
COPY management-service/pom.xml management-service/
COPY ingestion-service/pom.xml ingestion-service/
COPY delivery-service/pom.xml delivery-service/
COPY bff-service/pom.xml bff-service/
COPY discovery-server/pom.xml discovery-server/
COPY contracts/src/ contracts/src/
COPY management-service/src/ management-service/src/
# CI runs the tests (./mvnw verify); the image only packages. The cache keeps Maven and the dependencies between builds.
# The cache is locked: Compose builds the images at once, and two builds that install Maven into it or write to it at
# the same time break each other: the Maven Wrapper takes a half-copied Maven for an installed one. Builds wait.
# The repackaged jar is the only management-service-*.jar in target, so cp fails if that ever changes. Its layers are
# extracted so that a code change rebuilds only the application layer.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    sh ./mvnw --batch-mode --no-transfer-progress -pl management-service -am package -Dmaven.test.skip=true \
    && cp management-service/target/management-service-*.jar application.jar \
    && java -Djarmode=tools -jar application.jar extract --layers --destination extracted --application-filename application.jar

FROM eclipse-temurin:21.0.13.1_2-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
# A fixed, unprivileged user. The application's files stay owned by root, so the process cannot change them.
RUN addgroup -S -g 10001 hookferry && adduser -S -D -H -u 10001 -G hookferry -h /application hookferry
WORKDIR /application
COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./
USER 10001:10001
EXPOSE 8080
# Java is PID 1, so it receives SIGTERM and Spring Boot shuts down gracefully. The heap is 60 % of the container's
# memory limit, leaving room for metaspace, threads and buffers; out of memory, the JVM exits and Docker restarts it.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "application.jar"]
