# syntax=docker/dockerfile:1
# One Dockerfile for every service:
#   docker build -f docker/service.Dockerfile --build-arg MODULE=session-service -t chargeflow/session-service:dev .
ARG MODULE

FROM maven:3.9-eclipse-temurin-21 AS build
ARG MODULE
WORKDIR /src
COPY pom.xml .
COPY common/pom.xml common/
COPY common-web/pom.xml common-web/
COPY station-simulator/pom.xml station-simulator/
COPY ocpp-gateway/pom.xml ocpp-gateway/
COPY session-service/pom.xml session-service/
COPY billing-service/pom.xml billing-service/
COPY api-dashboard/pom.xml api-dashboard/
COPY ocpi-service/pom.xml ocpi-service/
COPY anomaly-service/pom.xml anomaly-service/
COPY e2e/pom.xml e2e/
COPY common/src common/src
COPY common-web/src common-web/src
COPY ${MODULE}/src ${MODULE}/src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -pl ${MODULE} -am package -DskipTests -DskipITs
RUN mkdir /extracted \
 && cp ${MODULE}/target/${MODULE}-*.jar /tmp/app.jar \
 && java -Djarmode=tools -jar /tmp/app.jar extract --layers --destination /extracted

FROM eclipse-temurin:21-jre-alpine AS run
ARG PORT=8080
# The base image is rebuilt less often than Alpine publishes security fixes, and the CI Trivy gate fails
# on any fixable HIGH finding, so pull the current package versions into the runtime image.
# APK_REFRESH changes on every CI run (images.yml passes the run id). Without it the layer cache keeps the
# result of an old `apk upgrade`, so a package fixed since then (sqlite-libs, December 2026) stays vulnerable.
ARG APK_REFRESH=local
RUN echo "apk refresh: ${APK_REFRESH}" && apk upgrade --no-cache
RUN addgroup -g 10001 chargeflow && adduser -u 10001 -G chargeflow -S -H chargeflow
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER 10001:10001
EXPOSE ${PORT}
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
