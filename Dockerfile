FROM eclipse-temurin:25-jdk-noble AS build
ARG TARGETARCH
WORKDIR /build

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/ src/
RUN --mount=type=cache,id=tg-filter-notificator-maven,target=/root/.m2 \
    sh ./mvnw -B -DskipTests \
    -Dtdlight.natives.classifier="linux_${TARGETARCH}_gnu_ssl3" package

FROM eclipse-temurin:25-jre-noble
RUN apt-get update \
    && apt-get install -y --no-install-recommends libssl3t64 libstdc++6 zlib1g \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system app \
    && useradd --system --gid app app \
    && install -d -m 700 -o app -g app /var/lib/tdlib /run/tg-filter

WORKDIR /app
COPY --from=build /build/target/tg-filter-notificator-*.jar /app/app.jar
ENV TELEGRAM_DATABASE_DIRECTORY=/var/lib/tdlib
ENV TELEGRAM_AUTH_SOCKET=/run/tg-filter/auth.sock
USER app
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/app.jar"]
