# syntax=docker/dockerfile:1.7
#
# kk-studio app image.
#
# Multi-stage parallel build:
#   1. ide-static-builder: stages shared VS Code core static assets from the five
#      official code-server archives. Only invalidates when runtime-manifest.json
#      or stage-ide-static.mjs changes.
#   2. frontend-builder: installs and compiles client/web with Node 24. Only
#      invalidates when client/web changes.
#   3. builder: compiles server/ Java modules, then copies pre-built frontend and
#      ide-static assets into the distribution Fat JAR. Editing client/web reuses
#      the compiled Java layer; editing server/ reuses both static builder layers.
#
# Runtime: Temurin JRE 21 (Ubuntu 24.04 Noble base) with FFmpeg, Git and
# a libheif metadata probe. The Fat JAR ships in the image; no Maven, Node, compiler or source.
# Healthcheck uses `curl` against `/actuator/health`. The JVM runs as `kkstudio`.
#
# Two artifact targets share the same runtime stage:
#   - `source` (default, last stage): local/dev builds, using the multi-stage builders below.
#   - `verified-artifact`: CI main builds, copying the already verified app.jar
#     from the downloaded artifact context, with only the probe source in a named context.

# ---------- ide-static-builder ----------
FROM node:24.21.0-bookworm-slim AS ide-static-builder

WORKDIR /build

ARG KK_STUDIO_BUILD_HTTP_PROXY=""
ARG KK_STUDIO_BUILD_HTTPS_PROXY=""
ARG KK_STUDIO_BUILD_NO_PROXY=""

COPY environment/runtime-manifest.json environment/runtime-manifest.json
COPY scripts/dev/lib/stage-ide-static.mjs scripts/dev/lib/stage-ide-static.mjs

RUN HTTP_PROXY="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    HTTPS_PROXY="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    NO_PROXY="${KK_STUDIO_BUILD_NO_PROXY}" \
    http_proxy="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    https_proxy="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    no_proxy="${KK_STUDIO_BUILD_NO_PROXY}" \
    NODE_USE_ENV_PROXY=1 \
    KK_STUDIO_IDE_STATIC_OUTPUT=/build/ide-static \
    node scripts/dev/lib/stage-ide-static.mjs

# ---------- frontend-builder ----------
FROM node:24.21.0-bookworm-slim AS frontend-builder

WORKDIR /build/client/web

ENV NPM_CONFIG_FETCH_RETRIES=5 \
    NPM_CONFIG_FETCH_RETRY_FACTOR=2 \
    NPM_CONFIG_FETCH_RETRY_MINTIMEOUT=10000 \
    NPM_CONFIG_FETCH_RETRY_MAXTIMEOUT=60000

ARG KK_STUDIO_BUILD_HTTP_PROXY=""
ARG KK_STUDIO_BUILD_HTTPS_PROXY=""
ARG KK_STUDIO_BUILD_NO_PROXY=""

COPY client/web/package.json client/web/package-lock.json ./

RUN --mount=type=cache,id=kk-studio-npm,target=/root/.npm,sharing=locked \
    HTTP_PROXY="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    HTTPS_PROXY="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    NO_PROXY="${KK_STUDIO_BUILD_NO_PROXY}" \
    http_proxy="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    https_proxy="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    no_proxy="${KK_STUDIO_BUILD_NO_PROXY}" \
    npm ci

COPY client/web/ ./
COPY server/pom.xml /build/server/pom.xml

RUN npm run build -- --outDir /build/frontend-dist --emptyOutDir

# ---------- builder ----------
FROM maven:3.9.11-eclipse-temurin-21 AS builder

WORKDIR /build

ARG KK_STUDIO_BUILD_HTTP_PROXY=""
ARG KK_STUDIO_BUILD_HTTPS_PROXY=""
ARG KK_STUDIO_BUILD_NO_PROXY=""
ARG KK_STUDIO_MAVEN_BUILD_OPTS=""

COPY environment/runtime-manifest.json /build/environment/runtime-manifest.json
COPY server/ /build/server/

# Step 1: compile and package server modules (cached when only client/web changes).
RUN --mount=type=cache,id=kk-studio-maven,target=/root/.m2/repository,sharing=locked \
    HTTP_PROXY="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    HTTPS_PROXY="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    NO_PROXY="${KK_STUDIO_BUILD_NO_PROXY}" \
    http_proxy="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    https_proxy="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    no_proxy="${KK_STUDIO_BUILD_NO_PROXY}" \
    MAVEN_OPTS="${MAVEN_OPTS:-} ${KK_STUDIO_MAVEN_BUILD_OPTS}" \
      mvn -f server/pom.xml -U -pl web -am -DskipTests -B -ntp package

# Step 2: embed pre-built frontend & ide-static assets into the distribution Fat JAR.
COPY --from=frontend-builder /build/frontend-dist /build/frontend-dist
COPY --from=ide-static-builder /build/ide-static /build/ide-static

RUN --mount=type=cache,id=kk-studio-maven,target=/root/.m2/repository,sharing=locked \
    HTTP_PROXY="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    HTTPS_PROXY="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    NO_PROXY="${KK_STUDIO_BUILD_NO_PROXY}" \
    http_proxy="${KK_STUDIO_BUILD_HTTP_PROXY}" \
    https_proxy="${KK_STUDIO_BUILD_HTTPS_PROXY}" \
    no_proxy="${KK_STUDIO_BUILD_NO_PROXY}" \
    MAVEN_OPTS="${MAVEN_OPTS:-} ${KK_STUDIO_MAVEN_BUILD_OPTS}" \
      mvn -f server/pom.xml -Pdistribution -pl web -am -DskipTests -B -ntp \
        -Dkk-studio.frontend.dist=/build/frontend-dist \
        -Dkk-studio.ide.static=/build/ide-static \
        package \
    && cp server/web/target/kk-studio-web-*.jar /build/app.jar

# Local/dev source; verified builds shadow this stage with a single-directory context.
FROM scratch AS heif-probe-src
COPY deploy/local/media/kk-studio-heif-probe.c /kk-studio-heif-probe.c

# ---------- runtime ----------
FROM eclipse-temurin:21.0.12.1_1-jre-noble AS runtime-packages

ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    SERVER_PORT=8080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

# Refresh the Ubuntu base packages and install media tools and Git (which reads skill
# repositories over HTTPS) from the standard Noble repositories, where libheif receives
# public security updates. `curl` is already shipped by the JRE base image.
RUN set -eux; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes; \
    DEBIAN_FRONTEND=noninteractive apt-get install --yes --no-install-recommends ca-certificates ffmpeg git libheif1; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*; \
    command -v ffmpeg; \
    command -v ffprobe; \
    git --version; \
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
