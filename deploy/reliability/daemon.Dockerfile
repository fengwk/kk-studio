# syntax=docker/dockerfile:1
#
# kk-studio reliability / distributed Daemon image.
# Build the static daemon and package the same code-server/IDE runtime as the official archive.
# Node is included only as part of the managed code-server distribution and its bundled npm CLI.

ARG NODE_IMAGE=node:24.21.0-bookworm-slim

# ---------- builder ----------
FROM ${NODE_IMAGE} AS builder

ARG TARGETARCH

# Go archive SHA-256 values: https://go.dev/dl/?mode=json&include=all
RUN set -eux; \
    arch=$(dpkg --print-architecture); \
    case "$arch" in \
      amd64) sha256=7226736c2339719cda28fbf3a54d71aa63bcefe376e98cef00034268dab24840 ;; \
      arm64) sha256=3392582988a273a87ab5043ee1b2c9c17a2c3c00580bf9326c47a2e0aaaeac92 ;; \
      *) echo "ERROR: unsupported Go build architecture: $arch" >&2; exit 1 ;; \
    esac; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      ca-certificates curl git python3; \
    curl -fsSL --proto '=https' "https://go.dev/dl/go1.27.4.linux-$arch.tar.gz" -o /tmp/go.tar.gz; \
    echo "$sha256  /tmp/go.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/go.tar.gz -C /usr/local; \
    rm -f /tmp/go.tar.gz; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*

WORKDIR /build
COPY . /build

ENV NPM_CONFIG_FUND=false \
    NPM_CONFIG_AUDIT=false

# prepare-release.sh 用 HEAD 提交与提交时间戳写发行元数据；构建上下文按 .dockerignore 不含
# `.git`，所以这里只为一个可复现的打包元数据建一个临时提交。元数据不进入镜像：镜像只取归档内容。
RUN set -eux; \
    git init -q /build; \
    git -C /build add -A; \
    git -C /build -c user.name=kk-studio-builder -c user.email=builder@kk-studio.invalid \
      commit -q -m "docker build context"

# 目标架构决定静态 Go 二进制与冻结 code-server 归档的目标平台。
# buildx 提供 TARGETARCH；普通 `docker build` 缺省时按构建主机架构推导，二者都只接受
# amd64/arm64，其它架构显式失败而不是产出一个假跨平台镜像。
RUN set -eux; \
    arch="${TARGETARCH:-}"; \
    if [ -z "$arch" ]; then \
      case "$(uname -m)" in \
        x86_64) arch=amd64 ;; \
        aarch64 | arm64) arch=arm64 ;; \
        *) echo "ERROR: unsupported build architecture: $(uname -m)" >&2; exit 1 ;; \
      esac; \
    fi; \
    case "$arch" in \
      amd64 | arm64) ;; \
      *) echo "ERROR: unsupported target architecture: $arch" >&2; exit 1 ;; \
    esac; \
    version=$(sed -n 's/^var DaemonVersion = "\([^"]*\)"$/\1/p' environment/internal/config/version.go); \
    test -n "$version"; \
    GO_BIN=/usr/local/go/bin/go scripts/daemon/prepare-release.sh "v$version" linux "$arch"; \
    mkdir -p /distribution; \
    tar -xzf "environment/release/linux-$arch/kk-cli-v$version-linux-$arch.tar.gz" \
      -C /distribution; \
    test -x /distribution/kk-cli; \
    test -x /distribution/runtime/code-server/lib/node

# CI 可用同提交的发行归档替代 builder；npm 载荷始终从固定 Node 镜像独立生成。
FROM ${NODE_IMAGE} AS npm-cli

ENV NPM_CONFIG_FUND=false \
    NPM_CONFIG_AUDIT=false

# npm CLI 取自官方 Node 镜像，运行期由冻结 Node 执行，因此不在镜像里引入第二个 Node；
# 放在约定的全局 npm 路径，便于工具按标准布局解析 npm 自带依赖。
#
# npm 自带的依赖比 npm 自身发版更慢，其中数个包在官方镜像里仍是已知漏洞版本。这里只把有上游
# 修复版本的包换成官方同主版本修复版（不引入私有补丁、不替换 npm 自身的解包逻辑）；没有上游修复
# 的包保持原样，由 supply-chain 扫描如实暴露。
# Hex SHA-512 values from dist.integrity at https://registry.npmjs.org/<package>/<version>.
RUN set -eux; \
    archives=$(mktemp -d); \
    cd "$archives"; \
    printf '%s\n' \
      '628bd0debce168b308ac38cd0cc90d4b4d6d79af77aa11211b9c72f1febe47497e770dca8bee6c0a822823de368ae2d94c75a881692d830543854d3d88d12299  brace-expansion-5.0.12.tgz' \
      '03591dabfb526f9423bcabc032022812f0c12202fba9aa953ff8e4bd2c1861167d884cef3e9a29c69db041fbb74ae6511eda47371327f05b346d2fa07f95e6c2  ip-address-10.7.3.tgz' \
      'cd6a5d4d50f9e07e3c088c9b2f4ad6437ba4a5bf5ddb7c0cede1f946d7dd99e3fbd1c587363b5fa3b3f8bd95fee42a0370ee772783eee6e5e9ee535f8dce8344  undici-6.28.1.tgz' > SHA512SUMS; \
    npm pack brace-expansion@5.0.12 --pack-destination "$archives"; \
    npm pack ip-address@10.7.3 --pack-destination "$archives"; \
    npm pack undici@6.28.1 --pack-destination "$archives"; \
    sha512sum -c SHA512SUMS; \
    cd /usr/local/lib/node_modules/npm/node_modules; \
    rm -rf brace-expansion ip-address undici; \
    mkdir brace-expansion ip-address undici; \
    tar -xzf "$archives/brace-expansion-5.0.12.tgz" -C brace-expansion --strip-components=1; \
    tar -xzf "$archives/ip-address-10.7.3.tgz" -C ip-address --strip-components=1; \
    tar -xzf "$archives/undici-6.28.1.tgz" -C undici --strip-components=1; \
    rm -rf "$archives"

RUN set -eux; \
    mkdir -p /npm-payload; \
    cp -R /usr/local/lib/node_modules/npm/. /npm-payload/

# ---------- runtime ----------
FROM debian:bookworm-slim

ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    PATH=/usr/local/bin:/usr/bin:/bin

# 只刷新基础包并安装 Daemon 真正用到的宿主工具：bash（能力和用例脚本）、git（Git 能力与
# reliability 快照）、libstdc++（code-server 自带 Node 运行时的 C++ 运行库）、ca-certificates（HTTPS 依赖下载）。
RUN set -eux; \
    apt-get update; \
    DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes; \
    apt-get install -y --no-install-recommends \
      bash ca-certificates git libstdc++6; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*; \
    /usr/sbin/groupadd --gid 10001 kkdaemon; \
    /usr/sbin/useradd --uid 10001 \
            --gid kkdaemon \
            --home-dir /home/kkdaemon \
            --create-home \
            --shell /bin/bash \
            --comment "kk-studio reliability daemon" \
            kkdaemon; \
    mkdir -p /opt/kk-studio /workspace; \
    chown -R kkdaemon:kkdaemon /opt/kk-studio /workspace /home/kkdaemon

COPY --from=builder --chown=kkdaemon:kkdaemon /distribution /opt/kk-studio/daemon
COPY --from=npm-cli --chown=root:root /npm-payload /usr/local/lib/node_modules/npm
COPY deploy/reliability/daemon-entrypoint.sh /usr/local/bin/kk-cli-entrypoint
RUN set -eux; \
    chmod 0755 /usr/local/bin/kk-cli-entrypoint; \
    ln -s /opt/kk-studio/daemon/runtime/code-server/lib/node /usr/local/bin/node; \
    printf '%s\n' '#!/bin/sh' \
      'exec /usr/local/bin/node /usr/local/lib/node_modules/npm/bin/npm-cli.js "$@"' >/usr/local/bin/npm; \
    printf '%s\n' '#!/bin/sh' \
      'exec /usr/local/bin/node /usr/local/lib/node_modules/npm/bin/npx-cli.js "$@"' >/usr/local/bin/npx; \
    chmod 0755 /usr/local/bin/npm /usr/local/bin/npx; \
    node --version; \
    npm --version; \
    test -x /opt/kk-studio/daemon/kk-cli; \
    test -w /workspace

WORKDIR /workspace
USER 10001:10001

ENTRYPOINT ["/usr/local/bin/kk-cli-entrypoint"]
