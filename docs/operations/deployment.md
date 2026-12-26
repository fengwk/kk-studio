# 部署与运行

生产部署先准备 Studio Server、PostgreSQL 和 S3 兼容存储，再配置主站与独立 IDE 的访问地址（Origin）。已有镜像可从[运行配置与凭据](#运行配置与凭据)开始，再核对[生产部署与反向代理](#生产部署与反向代理)。下图展示双节点部署；单节点无需节点间连接。

```mermaid
---
title: 生产部署
---
flowchart TD
  Browser["浏览器"] --> MainProxy["主站 Origin（HTTPS）"]
  Browser --> IdeProxy["独立 IDE Origin"]
  subgraph Cluster["Studio Server 集群"]
    direction LR
    NodeA["Studio A（:8080）"] <-->|"/ws/cluster<br>TLS + HMAC"| NodeB["Studio B（:8080）"]
  end
  MainProxy --> Cluster
  IdeProxy --> Cluster
  Daemon["宿主 Daemon"] -->|"/ws/daemon<br>Noise IK"| Cluster
  Cluster --> PG[("PostgreSQL 17")]
  Cluster --> S3[("S3 / MinIO")]
```

## 构建与容器镜像

### 构建可运行产物

```bash
# 需确保 JAVA_HOME 指向 JDK 21，且本机具备 Node 24
./scripts/dev/package-distribution.sh --clean
```

- **产物与资源打包**：产物为 `server/web/target/kk-studio-web-<version>.jar`（由 [`server/web/pom.xml`](../../server/web/pom.xml) 装配）。[`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) 先独立完成两项静态资源准备，再通过 `-f server/pom.xml -Pdistribution` 传入显式目录属性打包：
  - 在 [`client/web`](../../client/web/package.json) 执行前端构建，并由 Maven 将产物打入 `BOOT-INF/classes/static`；
  - 按 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json) 摘要缓存并复用五平台共享 IDE 核心静态资源（`runtime/cache/ide-static/`），打入 `BOOT-INF/classes/ide-static/`；缺少任一输入目录时 `-Pdistribution` 直接失败退出。
- **内置插件**：`minimax-mavis` 和 `opencli` 由 `server/web/pom.xml` 的 `runtime` scope 依赖在构建期决定。**共享同一数据库的多节点必须运行完全相同的 Fat JAR 与插件集合。**
- **应用默认行为**：监听 `8080`，启用 gzip，Actuator 仅暴露 `/actuator/health`，SPA BrowserRouter 由应用自动 fallback 到 `index.html`；内置 Micrometer Tracing + OTel bridge（W3C `traceparent`，`baggage.enabled=false`、`otlp.enabled=false`，无需 javaagent）。

### 容器镜像（[`deploy/local/Dockerfile`](../../deploy/local/Dockerfile)）

- **并行多阶段构建**：BuildKit 并行执行三个构建阶段——`ide-static-builder`（`node:24.21.0-bookworm-slim`，仅依赖 `environment/runtime-manifest.json` 与暂存脚本）、`frontend-builder`（`node:24.21.0-bookworm-slim`，依赖 `client/web` 与提供项目版本的 [`server/pom.xml`](../../server/pom.xml)）与 `builder`（`maven:3.9.11-eclipse-temurin-21`，先编译 `server/`，再复制前两阶段产物装配发行 Fat JAR）。只改前端复用 Java 编译层，只改后端源码且不改项目版本 POM 时，复用前端与 IDE 静态层。
- **运行基础镜像**：`eclipse-temurin:21.0.12.1_1-jre-noble`，内置 `git`、`ca-certificates`、`ffmpeg`、`libheif1` 与 `kk-studio-heif-probe`。Compose 中第三方镜像均以 SHA256 digest 固定。
- **双构建目标**：默认 `source`（源码构建，用于本地与 `dev`），CI `main` 使用 `verified-artifact`（复用已验收 JAR 与 `heif-probe-src`）。
- **运行约定**：以非 root 用户 `kkstudio:kkstudio`（UID/GID `10001`）运行，`JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0`，预建 `/app/logs` 与 `/app/execution-exits`。
- **健康检查**：默认 `HEALTHCHECK` 探测 `http://127.0.0.1:8080/actuator/health`（15s 间隔 / 5s 超时 / 60s 启动宽限 / 6 次重试；镜像默认固定以 HTTP 探测；应用直接启用 `server.ssl` 时须同步改写镜像 health check，使用 HTTPS 并配置 CA 与目标地址解析）。
- **构建代理参数**：`KK_STUDIO_BUILD_HTTP_PROXY`、`KK_STUDIO_BUILD_HTTPS_PROXY`、`KK_STUDIO_BUILD_NO_PROXY`、`KK_STUDIO_MAVEN_BUILD_OPTS`（仅构建期生效，不进入运行镜像）。

## 运行配置与凭据

### Profile 与必填参数

生产必须使用 `SPRING_PROFILES_ACTIVE=prod`（仅加载唯一 Flyway 基线 `classpath:db/migration`、`server.forward-headers-strategy=framework`，严禁与 `dev` / `e2e` 混用）。所有必填参数无默认值，缺失即拒绝启动：

| 类别 | 环境变量 | 要求与默认值 |
| --- | --- | --- |
| **数据库** | `KK_STUDIO_DB_URL`、`KK_STUDIO_DB_USER`、`KK_STUDIO_DB_PASSWORD` | 必填，PostgreSQL 17 |
| **对象存储（S3）** | `KK_STUDIO_STORAGE_S3_`：`ENDPOINT` / `REGION` / `BUCKET` / `ACCESS_KEY` / `SECRET_KEY` | 必填；桶须事先建好并保持私有，Studio 不会自动创建，启动时访问不到桶会直接失败；可选 `PUBLIC_ENDPOINT`（缺省回退服务端 endpoint） |
| **首次管理员** | `KK_STUDIO_BOOTSTRAP_ADMIN_`：`PASSWORD` / `USERNAME` | 空库首次启动必填密码（8–128 字符，非全空白且禁止 `kkstudio`）；用户名默认 `kkstudio`（1–32 字符 `^[a-z0-9][a-z0-9._-]*$`）。仅唯一 Flyway owner 初始化 |
| **IDE Origin** | `KK_STUDIO_IDE_ORIGIN`（`kk-studio.ide.origin`） | 可选，无默认值（留空即不使用 IDE）。值为 `scheme://host[:port]` 的裸 origin（无路径、query、fragment、userinfo）；未配置或与当前主站 origin 不满足下述规则时开窗返回 `IDE_ORIGIN_UNAVAILABLE`：HTTPS 主站要求同站不同 hostname 的 `https://` origin，局域网 HTTP 主站要求同主机不同端口的 `http://` origin |
| **退出确认卷** | `KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY` | 默认 `${user.dir}/.kkstudio/execution-exits`（镜像 `/app/execution-exits`），**每节点独占持久卷**，归 UID `10001` 所有（`0700` / `.lock` `0600`） |
| **优雅停止预算** | `DRAIN_TIMEOUT`（60s）+ `LEASE_DURATION`（30s） | `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT` + `DISPATCHER_LEASE_DURATION` 默认合计 90s，空间排期在此之前最多再用 10s；须配 `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=100s`、容器 `stop_grace_period: 120s` |
| **并发与资源预算** | `MODEL_MAX_CONCURRENCY`（16）· `TOOL_MAX_CONCURRENCY`（64）· `PLUGINS_RESOURCE_*` | 均带 `KK_STUDIO_` 前缀；插件远端资源默认 `max-bytes=256MiB`（硬上限 `1GiB`，仅 HTTPS、禁重定向、DNS 固定 IP）；Subagent 并发归系统设置 `aiRuntime.subagent*` |
| **多节点角色** | `SPRING_FLYWAY_ENABLED` · `WORKERS_ENABLED` · `DISPATCHER_*` | `KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED`；多节点部署时仅唯一节点开启 Flyway |

### 退出确认 Journal 运维守则

- **严禁破坏证据**：若节点因退出确认卷故障告警或滞留退出记录，**禁止抢先重启容器、清空卷或删除 `.lock`**；后台按 `1/2/4/8/16/30s` 退避重试，遇不变量冲突每 30s 复核，待数据库恢复后自动完成。
- **排空行为**：节点停止时先停止并移交空间排期，再按总 deadline 依次停止新认领与执行准入 → 等待本地执行自然结束 → 移交仍在运行的模型调用、后台命令与可重挂接的远端工具，Daemon 发送 `GOAWAY` 并释放路由租约 → 持久化退出证据并反注册集群节点。

### 出站网络策略（在线设置）

Backend 出站策略在 **系统设置 → 网络**（`backendNetwork`）中在线维护并按 `expectedVersion` CAS 保存，**不继承宿主机代理环境变量，也不被 Config Sync 覆盖**：

- `allowedPrivateDestinations`：精确主机名或 CIDR 白名单；默认拒绝私网、loopback 与 link-local，并将连接固定到同一次 DNS 解析的获准 IP（防止 DNS rebinding）。
- `proxyUrl` / `noProxyHosts`：仅支持无认证 `http://host:port`（留空即直连）；Provider、OpenCLI Hub 与 Mavis API 须直连固定 IP（命中代理时需加入 `noProxyHosts`）。
- **OpenCLI Hub**：在插件配置中指定 `baseUrl`，通过 Secret API 管理静态密钥 `apiKey` 和可选的 `instanceId`。修改 `baseUrl` 时须清除旧凭据。可先执行只读连接检查，确认连通性后再向 Hub 提交执行请求。
- Environment Daemon 代理完全独立，在各自环境卡片中配置，不覆盖宿主机工具链环境变量。

## 生产部署与反向代理

### Studio 与 IDE origin

浏览器通过两个分离的 Origin 访问工作台与托管 IDE，以实现安全隔离并共享版本化静态资源：

| 拓扑 | Studio Origin | IDE Origin（`KK_STUDIO_IDE_ORIGIN`） | Cookie 与安全说明 |
| --- | --- | --- | --- |
| **生产 HTTPS（推荐）** | `https://studio.example.com` | `https://studio-ide.example.com`（同站不同 hostname） | Studio 在 HTTPS 下用 `__Host-studio_session`（`Path=/; HttpOnly; SameSite=Strict; Secure`）；IDE 用 `kk_ide_session`，`Path` 为当前视图基址 `/ide/{envId}/{viewId}/`，`HttpOnly; SameSite=Strict`，仅当请求为 HTTPS 时加 `Secure`；两域 Cookie 严格隔离 |
| **局域网 HTTP** | `http://192.168.1.10:8080` | `http://192.168.1.10:8081`（同主机不同端口） | 同一主机 HTTP Cookie 不按端口隔离；Studio 在 HTTP 下改用 `studio_session`（不加 `Secure`）；核心工作台与 IDE 可用，Webview 与剪贴板读取需 HTTPS 或 `localhost` |

### 反向代理路由与转发要求

反向代理必须**剥离客户端伪造的 `Forwarded` / `X-Forwarded-*` 并注入可信头**，原样保留 `Origin` 与 `Host`：

| 入口路径 | 协议要求 | 关键代理配置 |
| --- | --- | --- |
| 主站 UI / `/api/**` / SPA | HTTP/HTTPS | 正常反代；禁止缓存 `/index.html` 与 API 响应，`/assets/**` 可长缓存 |
| `/ws/client` | WebSocket Upgrade | 透传 Upgrade 并设置长连接读写超时 |
| `/ws/daemon?environmentId=<UUID>` | WebSocket Upgrade | 原样转发 `upgrade` 与 `connection` 头，建议适当放宽读/写空闲超时 |
| `/ide-static/<codeServerVersion>/lib/vscode/...` | HTTP GET / HEAD | 强缓存版本化静态资源（`immutable`），由 IDE Origin 提供 |
| `/ide/{environmentId}/{viewId}/...` | 普通 HTTP/HTTPS | **无需 WebSocket Upgrade**（VS Code 数据连接走浏览器↔Daemon 端到端 `ide-data` Mux 流）；`/__ide/session` 依赖精确 `Origin` 与单源 CORS |

### 多节点内部 TLS

多节点共享同一 PostgreSQL 与 S3 时，配置 `kk-studio.cluster.internal-url`（**强制 `https://` origin**，非 HTTPS 启动失败）、`kk-studio.cluster.secret` 与 `kk-studio.cluster.ssl-bundle`（发起端信任材料，与 `server.ssl.bundle` 独立）：

- 节点间直连 `wss://<内部主机[:端口]>/ws/cluster`（不经后端 HTTP 代理），使用 **TLS 保障机密性/完整性 + HMAC-SHA256 保障节点身份与防重放**，且要求双方运行完全相同的 Studio 发行版本。
- 集群心跳默认 15s、租约默认 45s（`heartbeat-interval` ≥ 1ms 且严格小于 `node-lease`）。
- 支持两条 TLS 路径：**应用直接终结**（`spring.ssl.bundle.pem.*` + `server.ssl.bundle`）或 **本机反向代理终结**（保留有效 HTTPS 源与 WebSocket 升级）。

## 隔离栈与测试拓扑

仓库内置四套可复用的隔离 Compose 栈（E2E 入口另按次创建一个临时依赖栈），全部绑定 loopback 端口、隔离数据卷，互不干扰：

| 栈 | 配置与入口 | 端口与存储 | 用途 |
| --- | --- | --- | --- |
| **本地栈** (`kk-studio-local`) | [`deploy/local/README.md`](../../deploy/local/README.md) | App `8080`、IDE `8081`、PG `5432`（`kk_studio`）、MinIO `9000`（`kk-studio`），默认 `dev` | 本地试用与单机开发 |
| **离线测试栈** (`kk-studio-offline-test`) | [`deploy/test/README.md`](../../deploy/test/README.md) | App `18088`、PG `15432`、MinIO `19000`、mock `18089` | 存储、会话 与性能基线隔离验收 |
| **[`deploy/distributed`](../../deploy/distributed)：双节点零 App-to-App 网络栈** (`z0-distributed-stack`) | [`distributed.sh`](../../scripts/dev/verify/e2e/distributed.sh) | app-a/b `18082`/`18083`、HTTPS ingress `18482`/`18483`、PG `15433`、MinIO `19001`、mock `18090` | 验证多节点零直连网络、跨节点路由、Relay/P2P 与短排空（`drain=10s`/`lease=10s`）；`node-a-db`/`node-b-db`/`daemon-a/b/c` 均 `internal: true` |
| **[`deploy/reliability`](../../deploy/reliability)：App + Environment Daemon** (`kk-studio-reliability`) | [`stack.sh`](../../scripts/dev/verify/reliability/stack.sh)（位于 [`deploy/test/compose.yaml`](../../deploy/test/compose.yaml) `reliability` profile） | App `18091`（`e2e`）、TLS ingress `18443`、MinIO `19002`，内部网 `internal: true` | 可靠性回归与真实 Agent 验收 |

## 外部 Compose 与共享存储拓扑

[`shared-preview.sh`](../../scripts/dev/shared-preview.sh) 让开发机连接已有部署的 PostgreSQL 和 S3。**预览仍会写入共享数据**，例如登录会创建会话，保存设置会影响其他节点。只有获得数据所有者授权后才能使用；需要隔离时请选择本地栈。

脚本强制启用 `prod`，关闭本机 Flyway 迁移和 Harness 后台执行（`SPRING_FLYWAY_ENABLED=false`、`KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false`）。连接参数见[私有配置模板](../../scripts/dev/shared-preview.env.example)。

## 升级、恢复与发布边界

### 升级与跨协议注意

- 版本不一致的节点无法建立 `/ws/cluster`。多节点更换版本时，先停旧版本节点，再启动相同新版本的节点。
- 涉及 Daemon 控制协议升级时，须在各目标主机同步手动升级匹配版本的 `kk-cli`。

### 恢复与重建

当需要从空库按当前唯一基线 `V1__schema.sql` 重建（如大版本结构变更或灾备恢复）时，**必须先获得数据所有者明确授权**：

1. **导出配置**：登录用户通过 Config Sync 导出个人 YAML（`kk-studio-user-config-v1`），管理员导出系统设置 YAML（`kk-studio-system-settings-v1`）；导出不包含明文凭据、会话历史、Environment token 与 `allowedPrivateDestinations`。
2. **停写并全量备份**：停止所有应用与 Worker 实例，同步备份 PostgreSQL 与 S3 数据及部署密钥。
3. **冻结旧库并初始化空库**：执行 [`reset-database.sh`](../../scripts/ops/reset-database.sh)（先 `--dry-run` 预演）在仓库外完成逻辑备份与校验，将旧库原子重命名为 `<db>_pre_<UTCstamp>` 并新建空库；仅启动唯一 Flyway owner 节点完成 V1 初始化与管理员 bootstrap。

   脚本在连接数据库前拒绝解析后的 `PGHOST`、`PGHOSTADDR` 或 `PGPORT` 中的逗号，避免备份和重建连接到不同服务器。使用 `PGSERVICE` 时，所选服务条目必须只指定一台主机，脚本不检查服务文件。

4. **导入配置与补录凭据**：导入个人与系统设置 YAML，重新补录 Provider/Plugin 凭据、在系统设置核对 `allowedPrivateDestinations`，并为各主机重新绑定 Environment 卡片。
5. **验收与清理快照**：验证业务正常后，使用 `reset-database.sh --cleanup-snapshots` 按确认提示删除已冻结的 `<db>_pre_*` 快照库。

### 发布产物与凭据边界

- **镜像标签语义**：推送 `dev` 触发基础 preflight 并以 `source` stage 发布 `:dev`（及 commit SHA 标签）；推送 `main` 通过全量 CI 门禁后以 `verified-artifact` stage 发布 `:main` 与 commit SHA 标签（`linux/amd64`），同时留存应用验收归档（1 天）与 5 平台 Daemon 归档（30 天）。
- **Daemon Release 前置**：发布 `v<version>` tag 触发 Daemon Release 前，同一提交在 `main` 上的 `docker-publish` 工作流必须已完整通过。
- **凭据最小暴露**：镜像、日志、Config Sync 导出文件与运行报告绝不写入数据库密码、S3 密钥或第三方 API Key；生产凭据由外部密钥管理或受控环境文件注入。

## 清理

回收本地隔离测试栈与数据卷（仅针对对应测试项目，**切勿对生产卷执行 `-v`**）：

```bash
docker compose -p kk-studio-local -f deploy/local/compose.yaml down --volumes --remove-orphans
COMPOSE_PROFILES=app docker compose -p kk-studio-offline-test -f deploy/test/compose.yaml down --volumes --remove-orphans
./scripts/dev/verify/e2e/distributed.sh down --volumes
./scripts/dev/verify/reliability/stack.sh down --volumes
```

## 参考文档

- [Schema](../server/schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[系统设计](../system-design.md)
