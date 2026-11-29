# syntax=docker/dockerfile:1.7
#
# kk-studio app image.
#
# Builder: Maven 3.9.11 on Temurin JDK 21. Produces the Spring Boot Fat JAR for the
# `web` module via the `distribution` profile, which installs Node 24 + npm 11 and
# embeds the React build output into BOOT-INF/classes/static.
#
# Runtime: Temurin JRE 21 (Ubuntu 24.04 Noble base) with FFmpeg and a libheif
# metadata probe. The Fat JAR ships in the image; no Maven, Node, compiler or source.
# Healthcheck uses `curl` against `/actuator/health`. The JVM runs as `kkstudio`.
#
# Two artifact targets share the same runtime stage:
#   - `source` (default, last stage): local/dev builds, using the Maven builder below.
#   - `verified-artifact`: CI main builds, copying the already verified app.jar
#     from the downloaded artifact context, with only the probe source in a named context.
#
# ---------- builder ----------
FROM maven:3.9.11-eclipse-temurin-21 AS builder

WORKDIR /build

# Mitigate transient npm registry ECONNRESET during frontend-maven-plugin install.
ENV NPM_CONFIG_FETCH_RETRIES=5 \
    NPM_CONFIG_FETCH_RETRY_FACTOR=2 \
    NPM_CONFIG_FETCH_RETRY_MINTIMEOUT=10000 \
    NPM_CONFIG_FETCH_RETRY_MAXTIMEOUT=60000

# Copy the whole reactor. The tight `.dockerignore` excludes every output we do
# not need (target dirs, frontend node_modules/dist, IDE files, secrets, etc.).
COPY . .

# Build the Fat JAR with embedded React assets. BuildKit caches downloaded Maven
# and npm artifacts across source changes and failed network attempts; `-U`
# retries any transient resolution failure recorded in the cache. Tests are
# skipped because they run in dedicated CI steps.
ARG KK_STUDIO_BUILD_HTTP_PROXY=""
ARG KK_STUDIO_BUILD_HTTPS_PROXY=""
ARG KK_STUDIO_BUILD_NO_PROXY=""
ARG KK_STUDIO_MAVEN_BUILD_OPTS=""
RUN --mount=type=cache,id=kk-studio-maven,target=/root/.m2/repository,sharing=locked \
    --mount=type=cache,id=kk-studio-npm,target=/root/.npm,sharing=locked \
    HTTP_PROXY="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    HTTPS_PROXY="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    NO_PROXY="${KK_STUDIO_BUILD_NO_PROXY}" \
    http_proxy="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    https_proxy="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    no_proxy="${KK_STUDIO_BUILD_NO_PROXY}" \
    MAVEN_OPTS="${MAVEN_OPTS:-} ${KK_STUDIO_MAVEN_BUILD_OPTS}" \
      mvn -U -Pdistribution -pl web -am -DskipTests -B -ntp clean package \
    && cp web/target/kk-studio-web-*.jar /build/app.jar

# Local/dev source; verified builds shadow this stage with a single-directory context.
FROM scratch AS heif-probe-src
COPY deploy/local/media/kk-studio-heif-probe.c /kk-studio-heif-probe.c

# ---------- runtime ----------
FROM eclipse-temurin:21.0.12.1_1-jre-noble AS runtime-packages

ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    SERVER_PORT=8080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

# Refresh the Ubuntu base packages and install media tools from the standard Noble
# repositories, where libheif receives public security updates. `curl` is already
# shipped by the JRE base image.
RUN set -eux; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes; \
    DEBIAN_FRONTEND=noninteractive apt-get install --yes --no-install-recommends ffmpeg libheif1; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*; \
    command -v ffmpeg; \
    command -v ffprobe; \
    groupadd --system --gid 10001 kkstudio; \
    useradd --system --uid 10001 \
            --gid kkstudio \
            --home-dir /app \
            --shell /usr/sbin/nologin \
            --comment "kk-studio app" \
            kkstudio; \
    mkdir -p /app/logs /app/execution-exits; \
    chown -R kkstudio:kkstudio /app

FROM runtime-packages AS heif-probe-builder
RUN set -eux; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get install --yes --no-install-recommends gcc libc6-dev libheif-dev zlib1g-dev pkg-config; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*
COPY --from=heif-probe-src /kk-studio-heif-probe.c /tmp/kk-studio-heif-probe.c
RUN set -eu; \
    heif_flags="$(pkg-config --cflags --libs libheif)"; \
    cc -O2 -Wall -Wextra -Werror /tmp/kk-studio-heif-probe.c \
      $heif_flags -o /usr/local/bin/kk-studio-heif-probe

FROM runtime-packages AS runtime-base
COPY --from=heif-probe-builder /usr/local/bin/kk-studio-heif-probe /usr/local/bin/kk-studio-heif-probe
WORKDIR /app
USER kkstudio
RUN kk-studio-heif-probe --help

EXPOSE 8080

# Healthcheck runs as the unprivileged user; `curl` is on PATH inside the JRE
# image. Spring Boot exposes `/actuator/health` by default with the included
# actuator starter.
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=6 \
    CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1

# `init: true` in docker-compose adds a tiny init that forwards signals and
# reaps zombies, so we do not need tini inside the image.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

# CI main target: the context contains only the artifact verified by validate.
FROM runtime-base AS verified-artifact

COPY --chown=kkstudio:kkstudio app.jar /app/app.jar

# Local/dev default target: build the distribution Fat JAR from the source context.
FROM runtime-base AS source

COPY --from=builder --chown=kkstudio:kkstudio /build/app.jar /app/app.jar
