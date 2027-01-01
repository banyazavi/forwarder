FROM eclipse-temurin:25.0.5.1_2-jdk-noble AS build

WORKDIR /src

COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
COPY src src

RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar \
    && java -Djarmode=tools -jar build/libs/forwarder.jar extract --layers --destination layers

FROM eclipse-temurin:25.0.5.1_2-jre-noble

WORKDIR /app

# Dependencies rarely change, so keep them out of the layer that every code change replaces
COPY --from=build /src/layers/dependencies/ ./
COPY --from=build /src/layers/spring-boot-loader/ ./
COPY --from=build /src/layers/snapshot-dependencies/ ./
COPY --from=build /src/layers/application/ ./

ENV ACCESS_LOGGING_ENABLED=false
ENV FORWARDER_RESPONSE_TIMEOUT=60s
ENV FORWARDER_TARGET_HOST=
ENV SERVER_PORT=8080

EXPOSE 8080

USER 10001:10001

# The image has neither curl nor wget, but bash can open connections
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --start-interval=2s \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/$SERVER_PORT && printf 'GET /health HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"status\":\"UP\"' <&3"]

ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "forwarder.jar"]
