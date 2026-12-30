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
# 需 Maven、Node 24、npm 和 JDK 21
JAVA_HOME="$JAVA_HOME_21" ./scripts/dev/package-distribution.sh --clean
```

- **产物与资源打包**：产物为 `server/web/target/kk-studio-web-<version>.jar`（由 [`server/web/pom.xml`](../../server/web/pom.xml) 装配）。[`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) 先独立完成两项静态资源准备，再通过 `-f server/pom.xml -Pdistribution` 传入显式目录属性打包：
  - 在 [`client/web`](../../client/web/package.json) 执行前端构建，并由 Maven 将产物打入 `BOOT-INF/classes/static`；
  - 按 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json) 与暂存脚本的联合摘要缓存并复用五平台共享 IDE 核心静态资源（`runtime/cache/ide-static/`），打入 `BOOT-INF/classes/ide-static/`；缺少任一输入目录时 `-Pdistribution` 直接失败退出。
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

- **数据库**：PostgreSQL 17 必填 `KK_STUDIO_DB_URL`、`KK_STUDIO_DB_USER`、`KK_STUDIO_DB_PASSWORD`。
- **对象存储（S3）**：环境变量以 `KK_STUDIO_STORAGE_S3_` 开头。必填 `ENDPOINT`、`REGION`、`BUCKET`、`ACCESS_KEY`、`SECRET_KEY`；可选 `PUBLIC_ENDPOINT`（缺省回退服务端 endpoint）。桶须事先建好并保持私有，Studio 不会自动创建，启动时访问不到桶会直接失败。
- **首次管理员**：空库首次启动必填 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD`（8–128 字符，非全空白且禁止 `kkstudio`）。`KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME` 默认 `kkstudio`（1–32 字符，匹配 `^[a-z0-9][a-z0-9._-]*$`）。每个 prod 实例在数据库初始化后加锁检查：有启用的管理员即跳过；已有账号却无启用的管理员则拒绝启动。初始化成功后撤下首次密码，不能用它重置账号。
- **IDE Origin**：`KK_STUDIO_IDE_ORIGIN`（`kk-studio.ide.origin`）可选，无默认值，留空即不使用 IDE。值为 `scheme://host[:port]` 的裸 origin（无路径、query、fragment、userinfo）。HTTPS 主站要求同站不同 hostname 的 `https://` origin，局域网 HTTP 主站要求同主机不同端口的 `http://` origin。未配置或不满足规则时开窗返回 `IDE_ORIGIN_UNAVAILABLE`。
- **退出确认卷**：`KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY` 默认 `${user.dir}/.kkstudio/execution-exits`（镜像 `/app/execution-exits`）。**每节点独占持久卷**，归 UID `10001` 所有，目录权限 `0700`，`.lock` 权限 `0600`。
- **优雅停止预算**：Harness 的总截止时间由 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT`（默认 60s）加系统设置 `advanced.processorLeaseDurationMillis`（默认 30000ms）计算，不使用 Dispatcher 的认领租约。空间排期停止另有最多 10s 的预算。调整时同步核对 `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE`（默认 100s）及容器停止宽限（本地 Compose 为 120s）。
- **并发与资源预算**：`KK_STUDIO_MODEL_MAX_CONCURRENCY` 默认 16，`KK_STUDIO_TOOL_MAX_CONCURRENCY` 默认 64。`KK_STUDIO_PLUGINS_RESOURCE_*` 控制插件远端资源，默认 `max-bytes=256MiB`（硬上限 `1GiB`，仅 HTTPS、禁重定向、DNS 固定 IP）。子代理的深度和并发由系统设置 `aiRuntime.subagentMaxDepth`、`subagentMaxConcurrency`、`subagentMaxTotalConcurrency` 控制，不设置按步骤提醒的软预算。
- **后台任务调优**：下表参数通常保持默认值，修改后需重启节点。
- **多节点角色**：`SPRING_FLYWAY_ENABLED` 和 `KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED` 均默认开启。先启动唯一开启 Flyway 的节点完成初始化，再启动其余关闭 Flyway 的节点。关闭 Harness Worker 不等于只读。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `KK_STUDIO_HARNESS_DISPATCHER_LEASE_DURATION` | `30s` | Dispatcher 认领待办任务的租约，不是处理器租约或停机等待时间 |
| `KK_STUDIO_HARNESS_DISPATCHER_POLL_INTERVAL` | `1s` | 未收到唤醒通知时，检查待办任务的间隔 |
| `KK_STUDIO_HARNESS_DISPATCHER_REJECTION_DELAY` | `1s` | 任务已认领但本机工作线程未能接收时，重新排队的等待时间 |
| `KK_STUDIO_HARNESS_DISPATCHER_MAX_DISPATCH_TASKS` | `64` | 本机排队和运行中的任务总上限 |
| `KK_STUDIO_HARNESS_DISPATCHER_WORKER_CONCURRENCY` | `16` | 处理任务的线程数 |
| `KK_STUDIO_HARNESS_DISPATCHER_WORKER_QUEUE_CAPACITY` | `64` | 工作线程的等待队列长度 |
| `KK_STUDIO_STORAGE_MAINTENANCE_POLL_DELAY` | `30s` | 清理过期上传和对象的检查间隔 |
| `KK_STUDIO_STORAGE_MAINTENANCE_CLEANUP_LEASE` | `5m` | 节点认领一次清理后的租约时长 |
| `KK_STUDIO_PLUGINS_REFRESH_POLL_DELAY` | `1h` | 没有更早到期的凭据时，检查刷新任务的间隔 |
| `KK_STUDIO_PLUGINS_REFRESH_LEASE_DURATION` | `2m` | 节点认领一次凭据刷新后的租约时长 |
| `KK_STUDIO_PLUGINS_RESOURCE_CONNECT_TIMEOUT` | `5s` | 插件下载远端资源的连接超时 |
| `KK_STUDIO_PLUGINS_RESOURCE_REQUEST_TIMEOUT` | `30s` | 插件下载远端资源的请求超时 |
| `KK_STUDIO_PLUGINS_RESOURCE_UPLOAD_TIMEOUT` | `5m` | 插件上传会话资源的超时 |
| `KK_STUDIO_PLUGINS_RESOURCE_MAX_BYTES` | `268435456` | 单个插件资源的字节上限，最大 1 GiB |
| `KK_STUDIO_PLUGINS_RESOURCE_TEMP_DIRECTORY` | 空 | 暂存目录，须为绝对路径；空值使用 JVM 临时目录 |

启动时的 `HeadBucket` 只检查桶是否可访问，不验证浏览器直传。`PUBLIC_ENDPOINT` 应能从浏览器访问，HTTPS 主站应使用 HTTPS 存储入口。跨域时为主站配置桶 CORS，允许预签名上传、下载及所需请求头。代理须保留签名中的主机、路径、查询参数和请求头；验收时验证带 SHA-256 校验和与 `If-None-Match: *` 的上传成功且重复写入被拒绝；若健康检查通过但直传失败，先查浏览器能否访问公开入口、CORS 和代理改写，再查存储权限。不要记录完整预签名 URL。`kk-studio.storage.s3.write-timeout` 默认 2 分钟，至少 1 毫秒。

正式附件链接 `resource://files/<UUID>` 中的 UUID 是读取凭据，不是数据库中的数字 Blob ID。不要把链接当作可公开的诊断编号。恢复附件需同时恢复数据库中的引用与对应桶对象，不能只恢复其中一边。

### 退出确认 Journal 运维守则

- **严禁破坏证据**：若节点因退出确认卷故障告警或滞留退出记录，**禁止抢先重启容器、清空卷或删除 `.lock`**；后台按 `1/2/4/8/16/30s` 退避重试，遇不变量冲突每 30s 复核，待数据库恢复后自动完成。
- **排空行为**：节点停止时先停止并移交空间排期，再按总 deadline 依次停止新认领与执行准入 → 等待本机执行自然结束 → 移交仍在运行的 Builtin 模型调用和 Local Agent 执行 → 发送 `GOAWAY` 并释放 Daemon 路由租约 → 释放后台命令与可重挂接的远端工具的租约 → 持久化退出证据并反注册集群节点。

### 出站网络策略（在线设置）

管理员在 **系统设置 → 网络**（`backendNetwork`）中维护服务端出站策略，保存时用 `expectedVersion` 检查并发修改。该策略**不继承宿主机代理环境变量，也不被 Config Sync 覆盖**：

- `allowedPrivateDestinations`：精确主机名、IP 地址或 CIDR 白名单。IPv6 字面量按地址匹配，压缩与完整写法等价，不接受作用域 ID。默认拒绝私网、loopback 与 link-local，并将连接固定到同一次 DNS 解析的获准 IP（防止 DNS rebinding）。
- `proxyUrl` / `noProxyHosts`：仅支持无认证 `http://host:port`（留空即直连）；Provider、OpenCLI Hub 与 Mavis API 须直连固定 IP（命中代理时需加入 `noProxyHosts`）。
- **OpenCLI Hub**：在插件配置中指定 `baseUrl`，通过秘密补丁设置静态密钥 `apiKey`。修改 `baseUrl` 时须确认重置已有凭据。启用后可执行只读连接检查，验证 Hub 连通性与认证。
- 目标确实在内网时，只放行必要的主机名或 CIDR；若报不允许走代理，另核对 `noProxyHosts`，它不能替代私网白名单。Environment Daemon 的[卡片代理](environment-daemon.md#网络代理)独立配置，不覆盖宿主机工具链环境变量。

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
| `/ws/client?build=<version>` | WebSocket Upgrade | 保留版本参数，转发 Upgrade 并设置长连接读写超时 |
| `/ws/daemon?environmentId=<ID>` | WebSocket Upgrade | `ID` 是规范正十进制环境编号，不是宿主机复合选择器；保留参数与 Upgrade，并设置长连接空闲超时 |
| `/ide-static/<codeServerVersion>/lib/vscode/...` | HTTP GET / HEAD | 强缓存版本化静态资源（`immutable`），由 IDE Origin 提供 |
| `/ide/{environmentId}/{viewId}/...` | 普通 HTTP/HTTPS | **无需 WebSocket Upgrade**（VS Code 数据连接走浏览器↔Daemon 端到端 `ide-data` Mux 流）；视图路径下的 `__ide/session` 依赖精确 `Origin` 与单源 CORS |

### 多节点内部 TLS

多节点共享同一 PostgreSQL 与 S3 时，配置 `kk-studio.cluster.internal-url`（**强制 `https://` origin**，非 HTTPS 启动失败）、`kk-studio.cluster.secret` 与 `kk-studio.cluster.ssl-bundle`（发起端信任材料，与 `server.ssl.bundle` 独立）：

- 每个节点填写其他节点可访问的本机内部地址，所有节点使用同一非空秘密；两项缺一就不能参与跨节点路由。`ssl-bundle` 留空使用 JVM 默认信任。仅向集群开放内部入口，不向公网转发 `/ws/cluster`。
- 节点间直连 `wss://<内部主机[:端口]>/ws/cluster`（不经后端 HTTP 代理），使用 **TLS 保障机密性/完整性 + HMAC-SHA256 保障节点身份与防重放**，且要求双方运行完全相同的 Studio 发行版本。
- 保持各节点时钟同步，内部认证时间窗口 `auth-window` 默认 30s。集群心跳默认 15s、租约默认 45s（`heartbeat-interval` ≥ 1ms 且严格小于 `node-lease`）。
- 支持两条 TLS 路径：**应用直接终结**（`spring.ssl.bundle.pem.*` + `server.ssl.bundle`）或 **本机反向代理终结**（保留有效 HTTPS 源与 WebSocket 升级）。

### 单机多节点

同一主机上的多个 Studio 进程也要按节点配置。每个节点分配独立监听端口（容器内可以相同，但同一宿主监听地址不能重复发布该端口）、独占退出确认目录或卷，以及其他节点能访问的独立内部 HTTPS Origin。可由本机代理在不同端口或域名上终结 TLS，但每个内部 Origin 必须固定转发到对应节点，不能走负载均衡池。容器内不要用 `127.0.0.1` 指向另一个容器。

同一集群共享 PostgreSQL、私有桶、集群密钥和完全相同的发行包；部署 UUID 随数据库身份保存，不是节点 ID，也不是凭据。业务 ID 在 HTTP/JSON 中是规范正十进制字符串。每个 Server 启动时从共享库领取发号槽位（基线预置 `0`–`255`），与 Harness Worker 开关无关；不要手改槽位或复用退出确认卷。独立部署使用不同数据库和桶，不要把复制同一数据库得到的实例当成新身份。

先启动唯一开启 Flyway 的节点，确认 `/actuator/health` 正常，再启动其余节点。逐个检查内部地址的连通性、证书信任和版本；最后通过主站和 IDE 入口验证，并检查连接到不同节点的浏览器和 Daemon 能否协作。单个节点健康并不能证明集群路由正常。若启动时报 `No usable Snowflake worker window at startup`，检查各实例是否连接了预期数据库、基线是否已初始化以及是否还有可用槽位；不要通过清空槽位绕过。若仅跨节点失败，先核对内部 Origin 是否指到目标节点、所有节点的秘密是否一致，以及时钟和发行版本是否一致；不要把 `/ws/cluster` 临时暴露到公网。

## 隔离栈与测试拓扑

仓库内置四套可复用的隔离 Compose 栈（E2E 入口另按次创建一个临时依赖栈），默认只发布到回环地址，按 Compose 项目隔离数据卷：

| 栈 | 配置与入口 | 端口与存储 | 用途 |
| --- | --- | --- | --- |
| **本地栈** (`kk-studio-local`) | [`deploy/local/README.md`](../../deploy/local/README.md) | App `8080`、IDE `8081`、PG `5432`（`kk_studio`）、MinIO `9000`（`kk-studio`），默认 `dev` | 本地试用与单机开发 |
| **离线测试栈** (`kk-studio-offline-test`) | [`deploy/test/README.md`](../../deploy/test/README.md) | App `18088`、PG `15432`、MinIO `19000`、mock `18089` | 存储、会话与性能基线隔离验收 |
| **[`deploy/distributed`](../../deploy/distributed)：双节点零 App-to-App 网络栈** (`z0-distributed-stack`) | [`distributed.sh`](../../scripts/dev/verify/e2e/distributed.sh) | app-a/b `18082`/`18083`、HTTPS ingress `18482`/`18483`、PG `15433`、MinIO `19001`、mock `18090` | 验证多节点零直连网络、跨节点路由、Relay/P2P 与停机排空（`drain=10s`，处理器租约另由系统设置决定）；`node-a-db`/`node-b-db`/`daemon-a/b/c` 均 `internal: true` |
| **[`deploy/reliability`](../../deploy/reliability)：App + Environment Daemon** (`kk-studio-reliability`) | [`stack.sh`](../../scripts/dev/verify/reliability/stack.sh)（位于 [`deploy/test/compose.yaml`](../../deploy/test/compose.yaml) `reliability` profile） | App `18091`（`e2e`）、TLS ingress `18443`、MinIO `19002`，内部网 `internal: true` | 可靠性回归与真实 Agent 验收 |

## 外部 Compose 与共享存储拓扑

[`shared-preview.sh`](../../scripts/dev/shared-preview.sh) 让开发机连接已有部署的 PostgreSQL 和 S3。**预览仍会写入共享数据**，例如登录会创建会话，保存设置会影响其他节点。只有获得数据所有者授权后才能使用；需要隔离时请选择本地栈。

脚本强制启用 `prod`，关闭本机 Flyway 迁移和 Harness 后台执行（`SPRING_FLYWAY_ENABLED=false`、`KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false`）。连接参数见[私有配置模板](../../scripts/dev/shared-preview.env.example)。

## 升级、恢复与发布边界

### 升级与跨协议注意

- 版本不一致的节点无法建立 `/ws/cluster`。多节点更换版本时，先停旧版本节点，再启动相同新版本的节点。
- 涉及 Daemon 控制协议升级时，须在各目标主机同步手动升级匹配版本的 `kk-cli`。
- **Schema 变化需要重建数据库**：`V1__schema.sql` 是唯一的[初始 Schema 基线](../server/schema.md)，直接原地修改，不提供增量迁移。新版本改动该文件后，已初始化的数据库不能直接升级：先导出用户与系统 YAML，停止写入并备份，再按下方「恢复与重建」用空库启动。
- **基线不一致时拒绝启动**：Flyway 启动时先核对已执行基线的 checksum，不一致则抛出 `FlywayValidateException`，应用停止启动，旧表不变。设置 `SPRING_FLYWAY_ENABLED=false` 只会跳过核对，缺失的表和列仍会让业务 SQL 失败，不能代替重建。

### 恢复与重建

**先获得数据所有者授权，确认目标库、桶和恢复点。** 恢复业务数据与重建空库是两种不同操作。需要保留账号、会话或附件时，不要执行重置脚本。

- **备份**：阻断新写入，排空并停止所有实例（包括共享预览），确认没有进行中的对象上传。保存同一停写时段的 PostgreSQL 全库备份、角色与授权、私有桶对象和部署配置；单独保护密钥与每节点退出确认卷。宿主工作目录和 IDE 草稿需在对应主机另行备份。
- **恢复**：核验备份摘要，在隔离环境还原数据库及对应的对象存储，恢复必要权限，用匹配版本启动单节点。避免测试实例接入生产桶、Daemon 或外部任务。检查健康、管理员登录、会话记录、附件读写和退出确认记录，再开放流量。校验备份目录不能替代实际还原演练。

**仅重建空库时**，先由各用户导出个人 YAML（`kk-studio-user-config-v1`），管理员导出系统设置 YAML（`kk-studio-system-settings-v1`），再按上述要求停写备份。Config Sync 不包含凭据、会话历史或整个 `backendNetwork` 配置。

1. 断开目标库其他连接，全程禁止并发维护。准备 Node、`psql`、`pg_dump`、`pg_restore` 和 `createdb`。使用能读取全部数据并有 `CREATEDB` 的库所有者或超级用户，维护库（默认 `postgres`）须与目标库不同。模板库、禁连库、有自定义数据库 ACL 或库级角色设置的库不能重置。
2. 配置单主机连接。`--host`、`--port`、`--username`、`--database` 优先于对应 `VPS_POSTGRES_*` 变量，后者优先于 libpq 设置。用私有 `PGPASSFILE` 提供密码，工具不交互询问。解析后的 `PGHOST`、`PGHOSTADDR`、`PGPORT` 不得含逗号；使用 `PGSERVICE` 须自行检查服务文件。
3. 从仓库根目录预演（先设置 `TARGET_DB` 为实际库名），核对计划后才去掉 `--dry-run`，按提示输入目标库名确认。

   ```bash
   ./scripts/ops/reset-database.sh --database "${TARGET_DB:?}" --dry-run
   ```

   [重置脚本](../../scripts/ops/reset-database.sh) 在仓库外的私有目录（可用 `--work-dir` 指定，至少预留数据库大小加 64 MiB）生成 custom 格式 `.dump` 和 `.dump.sha256`，检查 `pg_restore --list` 与摘要后才改库。旧库改名为 `<db>_pre_YYYYMMDDTHHMMSSZ` 并禁止连接，新库按原元数据用临时名创建后再改名。**切换不是单个事务**。改名出错时，脚本会检查各库的 OID。仅确认原库已改名但尚未切换时，才尝试移除本次创建的临时库并恢复原库。切换完成后不回滚；无法确认各库身份时停止自动恢复。失败时保持停写，核实目标库、快照库与临时库的身份、连接状态和备份位置，不要直接重跑。
4. 用独立私有桶和新的节点卷启动唯一开启 Flyway 的实例，初始化 `V1__schema.sql` 与首个管理员。重建账号，核对网络策略，导入配置，补录凭据并重新绑定各环境。空库会生成新的部署 UUID 与传输身份；用新卡片的安装命令接入，不要复用原选择器或复制原卡片下的凭据。验证后再启动其余节点。
5. **单独清理快照**：先运行 `./scripts/ops/reset-database.sh --database "${TARGET_DB:?}" --cleanup-snapshots --dry-run`。去掉 `--dry-run` 并确认会删除列表中全部符合命名规则的禁连快照，包括最新一份。须有快照所有权或超级用户权限；不强断连接，失败即停，已删除的库不能回滚。此操作不删除备份文件或桶对象。

### 配置、共享资产与回收

- Config Sync 是配置迁移，不是备份。个人资产由各自所有者导入，管理员只导入系统设置。先核对预览中的缺失依赖：例如 Local Agent 所引用的环境、Builtin Agent 所引用的模型或 Direct Tool。目标部署须能提供对应插件工具；档案不会安装插件或携带插件凭据。
- 工作台看不到环境或 Agent 时，先核对当前空间成员资格，然后由资产所有者确认资产未删除且已共享到该空间。共享只授予使用权，不复制配置或凭据，也不保证环境在线。收回共享会关闭依赖该授权的排期，并触发在途执行复核；重新共享不会自动恢复旧执行或排期。
- 会话移入垃圾箱时不可当作永久删除。由所在空间的 Owner 查看垃圾箱、恢复会话或明确确认永久删除；清理数据库快照或桶对象不能代替会话回收操作。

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

上级：[部署与维护](README.md) · [文档入口](../README.md)
