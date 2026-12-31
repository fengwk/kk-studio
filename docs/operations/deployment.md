# 部署与运行

部署对外工作台时，先决定运行几个 Studio Server 实例（节点）。已有镜像可直接[准备数据和节点配置](#运行配置与凭据)，再[配置代理](#生产部署与反向代理)、[启动验收](#首次启动与验收)。已有业务数据先读[升级注意事项](#升级与跨协议注意)。

哪些连接必须可达？箭头从发起方指向目标，主站和可选编辑器（IDE）入口都转发到 Studio。

```mermaid
---
title: 生产部署
---
flowchart TD
  Daemon["执行机 Daemon"] -->|WebSocket| Main["主站入口"]
  Browser["浏览器"] --> Main
  Browser --> IDE["独立 IDE 入口"]
  Main --> Studio["Studio 节点"]
  IDE --> Studio
  Studio --> PG[("PostgreSQL 17")]
  Studio --> S3[("私有对象桶")]
  Browser -->|预签名直传| S3
```

数据库保存账号、会话和附件引用，兼容 S3 的对象桶保存文件。多节点共享这两处数据，另需[节点间专用连接](#多节点内部-tls)。浏览器直传不经过 Studio，不能只在服务端测桶。

## 构建与容器镜像

### 构建可运行产物

在构建机仓库根目录执行，成功后核对下列 JAR。若要直接构建包含运行依赖的镜像，也可从同一目录执行 `docker build -f deploy/local/Dockerfile -t kk-studio:source .`。

```bash
# 需 Maven、Node 24、npm 和 JDK 21
JAVA_HOME="$JAVA_HOME_21" ./scripts/dev/package-distribution.sh --clean
```

- **产物与资源打包**：产物为 `server/web/target/kk-studio-web-<version>.jar`（由 [`server/web/pom.xml`](../../server/web/pom.xml) 装配）。[`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) 先独立完成两项静态资源准备，再通过 `-f server/pom.xml -Pdistribution` 传入显式目录属性打包：
  - 在 [`client/web`](../../client/web/package.json) 执行前端构建，并由 Maven 将产物打入 `BOOT-INF/classes/static`；
  - 按 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json) 与暂存脚本的联合摘要缓存并复用五平台共享 IDE 核心静态资源（`runtime/cache/ide-static/`），打入 `BOOT-INF/classes/ide-static/`；缺少任一输入目录时 `-Pdistribution` 直接失败退出。
- **直接运行 JAR**：运行账号需要 JDK 21、Git、`ffmpeg`、`ffprobe`，并为 HEIF 媒体准备 `kk-studio-heif-probe` 与 libheif。可参照[镜像构建](../../deploy/local/Dockerfile)使用[探针源码](../../deploy/local/media/kk-studio-heif-probe.c)编译。用同一账号检查这些命令可执行且临时目录可写。官方应用镜像已包含运行依赖。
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

首次部署先在数据库主机创建 PostgreSQL 17 空库并授权应用账号建表和读写，在对象存储端创建私有桶。确认每个节点能访问两者，凭据由密钥管理或受控环境文件注入。

在每台 Server 主机显式设置 `SPRING_PROFILES_ACTIVE=prod`。默认是 `dev`，生产严禁与 `dev` / `e2e` 混用。生产配置只从 `classpath:db/migration` 加载数据库初始化工具 Flyway 的基线，并设置 `server.forward-headers-strategy=framework`。缺少必填值将拒绝启动。

- **数据库**：必填 `KK_STUDIO_DB_URL`（`jdbc:postgresql://<主机>:<端口>/<库名>`）、`KK_STUDIO_DB_USER`、`KK_STUDIO_DB_PASSWORD`。
- **对象存储（S3）**：环境变量以 `KK_STUDIO_STORAGE_S3_` 开头。必填 `ENDPOINT`、`REGION`、`BUCKET`、`ACCESS_KEY`、`SECRET_KEY`；可选 `PUBLIC_ENDPOINT`（缺省回退服务端 endpoint）。桶须事先建好并保持私有，Studio 不会自动创建，启动时访问不到桶会直接失败。
- **首次管理员**：空库首次启动必填 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD`（8–128 字符，非全空白且禁止 `kkstudio`）。`KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME` 默认 `kkstudio`（1–32 字符，匹配 `^[a-z0-9][a-z0-9._-]*$`）。每个 prod 实例在数据库初始化后加锁检查：有启用的管理员即跳过；已有账号却无启用的管理员则拒绝启动。初始化成功后撤下首次密码，不能用它重置账号。

### 每个节点的入口、卷和角色

- **IDE 访问源（Origin）**：`KK_STUDIO_IDE_ORIGIN`（`kk-studio.ide.origin`）可选，无默认值，留空即不使用 IDE。值为 `scheme://host[:port]` 的裸 origin（无路径、query、fragment、userinfo）。HTTPS 主站要求同站不同 hostname 的 `https://` origin，局域网 HTTP 主站要求同主机不同端口的 `http://` origin。未配置或不满足规则时开窗返回 `IDE_ORIGIN_UNAVAILABLE`。
- **退出确认卷**：`KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY` 默认 `${user.dir}/.kkstudio/execution-exits`。镜像预建了 `/app/execution-exits`，单独运行镜像时需显式将变量指向该挂载点。**每节点独占持久卷**，归运行用户（镜像 UID `10001`）所有，目录权限 `0700`，`.lock` 权限 `0600`。
- **多节点角色**：`SPRING_FLYWAY_ENABLED` 和 `KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED` 均默认开启。只让首节点执行 Flyway，其他节点设 `SPRING_FLYWAY_ENABLED=false`。关闭后台执行线程（Harness Worker）不等于只读。

### 资源和停机预算

- **优雅停止预算**：Harness 的总截止时间由 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT`（默认 60s）加系统设置 `advanced.processorLeaseDurationMillis`（默认 30000ms）计算，不使用 Dispatcher 的认领租约。个人定时任务停止另有最多 10s 的预算。调整时同步核对 `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE`（默认 100s）及容器停止宽限（本地 Compose 为 120s）。
- **并发与资源预算**：`KK_STUDIO_MODEL_MAX_CONCURRENCY` 默认 16，`KK_STUDIO_TOOL_MAX_CONCURRENCY` 默认 64。`KK_STUDIO_PLUGINS_RESOURCE_*` 控制插件远端资源，默认 `max-bytes=256MiB`（硬上限 `1GiB`，仅 HTTPS、禁重定向、DNS 固定 IP）。子代理的深度和并发由系统设置 `aiRuntime.subagentMaxDepth`、`subagentMaxConcurrency`、`subagentMaxTotalConcurrency` 控制，不设置按步骤提醒的软预算。

下表是任务调度器（Dispatcher）、存储维护和插件的部署参数，通常保持默认值，修改后需重启节点。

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

### 浏览器直传与附件保护

启动时的 `HeadBucket` 只检查桶是否可访问，不验证浏览器直传。服务端写入超时 `kk-studio.storage.s3.write-timeout` 默认 2 分钟，至少 1 毫秒。

- **存储端**：`PUBLIC_ENDPOINT` 应能从浏览器访问，HTTPS 主站应使用 HTTPS 存储入口。跨域时为主站配置桶的跨域资源共享（CORS），允许预签名上传、下载及所需请求头。
- **代理端**：保留签名中的主机、路径、查询参数和请求头。不要记录完整预签名 URL。
- **浏览器端**：验收时验证带 SHA-256 校验和与 `If-None-Match: *` 的上传成功且重复写入被拒绝。若健康检查通过但直传失败，先查浏览器能否访问公开入口、CORS 和代理改写，再查存储权限。

正式附件链接 `resource://files/<UUID>` 中的 UUID 是读取凭据，不是数据库中的数字 Blob ID。不要把链接当作可公开的诊断编号。恢复附件需同时恢复数据库中的引用与对应桶对象，不能只恢复其中一边。

### 退出确认 Journal 运维守则

- **严禁破坏证据**：若节点因退出确认卷故障告警或滞留退出记录，**禁止抢先重启容器、清空卷或删除 `.lock`**；后台按 `1/2/4/8/16/30s` 退避重试，遇不变量冲突每 30s 复核，待数据库恢复后自动完成。
- **排空行为**：节点停止时先停止并移交个人定时任务，再按总 deadline 依次停止新认领与执行准入 → 等待本机执行自然结束 → 移交仍在运行的 Builtin 模型调用和 Local Agent 执行 → 发送 `GOAWAY` 并释放 Daemon 路由租约 → 释放后台命令与可重挂接的远端工具的租约 → 持久化退出证据并反注册集群节点。

### 出站网络策略（在线设置）

管理员在 **系统设置 → 网络**（`backendNetwork`）中维护服务端出站策略，保存时用 `expectedVersion` 检查并发修改。该策略**不继承宿主机代理环境变量，也不被 Config Sync 覆盖**：

- `allowedPrivateDestinations`：精确主机名、IP 地址或 CIDR 白名单。IPv6 字面量按地址匹配，压缩与完整写法等价，不接受作用域 ID。默认拒绝私网、loopback 与 link-local，并将连接固定到同一次 DNS 解析的获准 IP（防止 DNS rebinding）。
- `proxyUrl` / `noProxyHosts`：仅支持无认证 `http://host:port`（留空即直连）；Provider、OpenCLI Hub 与 Mavis API 须直连固定 IP（命中代理时需加入 `noProxyHosts`）。
- **Git 技能包**：导入和手动更新由 Server 执行。逐节点用服务账号运行 `git --version` 确认可执行，检查到仓库的 HTTPS 出站访问。即使填写 `git@host:owner/repo.git`，Server 也会转换为 HTTPS 地址；不要在 Daemon 主机配置 SSH 密钥来排除此类故障。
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

生产环境先让主站与启用的 IDE 域名解析到代理，在代理主机配置匹配的证书及到 Studio 的转发。限制后端端口只接受可信入口的流量。反向代理必须**剥离客户端伪造的 `Forwarded` / `X-Forwarded-*` 并注入可信头**，原样保留 `Origin` 与 `Host`：

| 入口路径 | 协议要求 | 关键代理配置 |
| --- | --- | --- |
| 主站 UI / `/api/**` / SPA | HTTP/HTTPS | 正常反代；禁止缓存 `/index.html` 与 API 响应，`/assets/**` 可长缓存 |
| `/ws/client?build=<version>` | WebSocket Upgrade | 保留版本参数，转发 Upgrade 并设置长连接读写超时 |
| `/ws/daemon?environmentId=<ID>` | WebSocket Upgrade | 连接使用 Noise IK；`ID` 是规范正十进制环境编号，不是宿主机复合选择器；保留参数与 Upgrade，并设置长连接空闲超时 |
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

## 首次启动与验收

1. **首台 Server 主机**：先只启动开启 Flyway 的节点。镜像入口已执行 `java -jar /app/app.jar`；直接运行发行包时，在已注入上述环境变量的服务账号下用 JDK 21 执行 `"$JAVA_HOME_21/bin/java" -jar "${STUDIO_JAR:?}"`，其中 `STUDIO_JAR` 指向发行 JAR。
2. **该进程所在主机或容器内**：默认 HTTP 监听下执行 `curl -fsS -i http://127.0.0.1:8080/actuator/health`，应返回 HTTP 200，正文含 `"status":"UP"`。应用直接提供 HTTPS 时改用证书匹配的主机名、实际端口和可信证书链。未达标先查生产配置、数据库基线、私有桶和退出卷，不启动后续节点。
3. **其余 Server 主机**：逐台启动并重复健康检查。从各节点确认能访问其他节点的内部地址，证书可信、版本一致，再加入代理转发池。单节点跳过此步。
4. **管理员浏览器**：从主站登录，确认工作台加载、`/ws/client` 升级成功。`prod` 空库首次创建管理员时会同时创建普通空间 `My Space`，在侧栏核对。空间可以删除，后续登录不会补建。确认首次管理员可用后从部署配置撤下首次密码。按需配置[出站网络](#出站网络策略在线设置)。
5. **执行机与浏览器**：按 [Daemon 安装与运行](environment-daemon.md)绑定环境，确认卡片就绪。新库没有预置 Agent，先在实际主站按[准备 Agent](../../README.md#准备-agent)配置一个可用的 Agent。按[创建会话](../../README.md#创建会话)执行一次任务，验证[附件上传与下载](#浏览器直传与附件保护)；启用 IDE 时确认能打开并读取指定目录。多节点还要让浏览器和 Daemon 分别接入不同节点复测。

### 节点故障定位

- 若启动时报 `No usable Snowflake worker window at startup`，检查各实例是否连接了预期数据库、基线是否已初始化以及是否还有可用槽位；不要通过清空槽位绕过。
- 若仅跨节点失败，先核对内部 Origin 是否指到目标节点、所有节点的秘密是否一致，以及时钟和发行版本是否一致；不要把 `/ws/cluster` 临时暴露到公网。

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

在运维机比对当前和目标发行版的 [V1 基线](../../server/schema/src/main/resources/db/migration/V1__schema.sql)及 Daemon 协议。基线不变时也先[停写备份](#恢复与重建)，再在各 Server 主机替换发行包，保留原数据库、桶和节点卷，按[启动顺序](#首次启动与验收)复验后放流量。

- 版本不一致的节点无法建立 `/ws/cluster`。多节点更换版本时，先停旧版本节点，再启动相同新版本的节点。
- 涉及 Daemon 控制协议升级时，须在各目标主机[手动升级匹配版本的 `kk-cli`](environment-daemon.md#跨协议版本升级)。
- **Schema 变化需要重建数据库**：`V1__schema.sql` 是唯一的[初始 Schema 基线](../server/schema.md)，直接原地修改，不提供增量迁移。新版本改动该文件后，已初始化的数据库不能直接升级：只有接受空库和配置迁移时才能按下方步骤重建。需要保留业务数据则停止升级，保留匹配版本和原数据。
- **基线不一致时拒绝启动**：Flyway 启动时先核对已执行基线的 checksum，不一致则抛出 `FlywayValidateException`，应用停止启动，旧表不变。设置 `SPRING_FLYWAY_ENABLED=false` 只会跳过核对，缺失的表和列仍会让业务 SQL 失败，不能代替重建。

### 恢复与重建

**先获得数据所有者授权，确认目标库、桶和恢复点。** 恢复业务数据与重建空库是两种不同操作。需要保留账号、会话或附件时，不要执行重置脚本。

- **备份**：在入口阻断新写入，在各主机[排空](#退出确认-journal-运维守则)并停止所有实例（包括共享预览），确认没有进行中的对象上传。由数据库与存储管理员保存同一停写时段的 PostgreSQL 全库备份、角色与授权、私有桶对象和部署配置；单独保护密钥与每节点退出确认卷。宿主工作目录和 IDE 草稿需在对应主机另行备份。
- **恢复**：在隔离的恢复主机核验备份摘要，还原数据库及对应的对象存储，恢复必要权限，用匹配版本启动单节点。避免测试实例接入生产桶、Daemon 或外部任务。检查健康、管理员登录、会话记录、附件读写和退出确认记录，再开放流量。校验备份目录不能替代实际还原演练。

### 独占重建空库

**仅重建空库时**，先由各用户导出个人 YAML（`kk-studio-user-config-v1`），管理员导出系统设置 YAML（`kk-studio-system-settings-v1`），再按上述要求停写备份。配置导入不会恢复空间、成员关系、会话历史或附件引用，也不包含凭据和 `backendNetwork` 配置。仅保留原桶不能恢复附件。

在能直连数据库的维护机操作。[重置脚本](../../scripts/ops/reset-database.sh)不管理服务，也不负责阻止新连接。

1. 断开目标库其他连接，全程禁止并发维护、自动重连或拉起服务。准备 Node、`psql`、`pg_dump`、`pg_restore` 和 `createdb`。使用能读取全部数据并有 `CREATEDB` 的库所有者或超级用户，维护库（默认 `postgres`）须与目标库不同。模板库、禁连库、有自定义数据库 ACL 或库级角色设置的库不能重置。
2. **只选一种单主机连接方式。** `--host`、`--port`、`--username`、`--database` 优先于对应的 `VPS_POSTGRES_HOST`、`VPS_POSTGRES_PORT`、`VPS_POSTGRES_USERNAME`、`VPS_POSTGRES_DATABASE`。任一参数或非空覆盖变量都会取消整个 `PGSERVICE`，即使只指定了 `--database`。仅覆盖密码不会取消服务配置。用私有 `PGPASSFILE` 提供密码，工具不交互询问。

   以下示例使用没有上述四个覆盖变量的终端，不传连接参数。直连时设置 `PGHOST`、`PGPORT`、`PGUSER` 和 `PGDATABASE`，不设 `PGSERVICE`；服务模式只设 `PGSERVICE` 选择已核实的服务条目。检查服务文件中的主机、库名及 TLS 设置。`PGHOST`、`PGHOSTADDR`、`PGPORT` 不得含逗号。
3. 在同一终端、仓库根目录执行。先核对 `\conninfo` 显示的实际主机、端口、用户和库名，再预演。计划无误后才去掉 `--dry-run`，按提示输入目标库名确认。

   ```bash
   psql -X --no-password -c '\conninfo'
   ./scripts/ops/reset-database.sh --dry-run
   ```

   预演显示 `Dry-run complete` 不代表已有备份。正式执行时脚本在仓库外的私有目录（可用 `--work-dir` 指定，至少预留数据库大小加 64 MiB）生成 custom 格式 `.dump` 和 `.dump.sha256`，检查 `pg_restore --list` 与摘要后才改库。旧库改名为 `<db>_pre_YYYYMMDDTHHMMSSZ` 并禁止连接，新库按原元数据用临时名创建后再改名。**切换不是单个事务**。仅在脚本以状态码 0 退出、看到 `Database reset complete.` 并核对备份、摘要和冻结快照位置后继续；失败时[核查库身份](#切换失败时核查身份)，不要直接重跑。
4. 回到首台 Server 主机，用独立私有桶和新的节点卷启动唯一开启 Flyway 的实例，初始化 `V1__schema.sql` 与首个管理员。重建账号，核对网络策略，导入配置，补录凭据并重新绑定各环境。空库会生成新的部署 UUID 与传输身份；用新卡片的安装命令接入，不要复用原选择器或复制原卡片下的凭据。验证后再启动其余节点。

### 切换失败时核查身份

保持停写，在维护机连接维护库，核实备份位置及 `pg_database` 中三个库名的 `oid`（数据库对象标识）和 `datallowconn`（是否允许连接）。改名不改变 OID，同名不代表同一个库。改名开始后若执行失败且尚未确认切换，脚本一次查询三个名称：

| 目标名 / 快照名 / 临时名对应的身份 | 脚本行为 |
| --- | --- |
| 原库 / 空缺 / 空缺，尚未确认原库改名 | 不改动数据库 |
| 空缺 / 原库 / 空缺或已确认是本次创建的新库 | 有临时库时先尝试强制删除该库，再尝试恢复原库名称和连接；核对恢复结果 |
| 本次新库 / 原库 / 空缺 | 切换已完成，即使脚本报错也不回滚 |
| 查询失败或身份不符 | 停止自动恢复，不凭库名删除或重试 |

### 验收后单独清理快照

**删除不可逆，范围包括最新一份。** 确认不再需要这些快照并获授权后，在维护机仓库根目录独占维护，先预演：

```bash
# 沿用上面核实过的同一组连接设置
psql -X --no-password -c '\conninfo'
./scripts/ops/reset-database.sh --cleanup-snapshots --dry-run
```

脚本匹配该库带时间戳的禁连、非模板快照，排除目标库和维护库。须有快照所有权或超级用户权限，且无活动连接。去掉 `--dry-run` 会重新列出候选，逐项核对后才输入目标库名确认删除全部。脚本按当次列表固定名称和 OID，确认后整体复核，逐库删除前再查，不强断连接。失败即停，已删除的库不能回滚。再次预演应无匹配项；清理不删除备份文件或桶对象。

### 配置、共享资产与回收

- Config Sync 是配置迁移，不是备份。个人资产由各自所有者导入，管理员只导入系统设置。先核对预览中的缺失依赖：例如 Local Agent 所引用的环境、Builtin Agent 所引用的模型或 Direct Tool。目标部署须能提供对应插件工具；档案不会安装插件或携带插件凭据。
- 用户工作台（Workbench）看不到环境或 Agent 时，请所有者核对共享的接收账号。共享只授予使用权，不允许改配置或转授，也不保证环境在线。空间成员资格不能代替资产授权。个人定时任务要求自有 Agent 和自有环境；目标失权或被删除后检查任务是否已停用，重新核对目标再启用。
- 删除最后一个公开分支也删除会话。操作前另存要保留的文件和草稿；现有目录不随分支删除，托管目录清理受工作树状态和整张卡片的 IDE 占用限制。若清理受阻，先检查未提交、未跟踪和被忽略的文件，协调用户保存共享草稿、[导出异常视图备份](environment-daemon.md#本地-ide-草稿恢复)并关闭视图。不要强删目录、锁或备份。

### 发布产物与凭据边界

- **镜像标签语义**：推送 `dev` 触发基础 preflight 并以 `source` stage 发布 `:dev`（及 commit SHA 标签）；推送 `main` 通过全量 CI 门禁后以 `verified-artifact` stage 发布 `:main` 与 commit SHA 标签（`linux/amd64`），同时留存应用验收归档（1 天）与 5 平台 Daemon 归档（30 天）。
- **Daemon Release 前置**：提交必须在 `main` 历史上，同一提交的 `main` push 必须通过 `docker-publish`（含镜像构建与推送），且该次验收的五平台归档仍可下载。推送与项目版本一致的 `v<version>` 标签才触发[正式发布](../../.github/workflows/daemon-release.yml)，手动触发只核对。发布后逐平台确认 GitHub Release 上的归档与 `.sha256` 文件齐全，不能用镜像标签或 CI 临时归档替代，也不覆盖已发布资产。
- **凭据最小暴露**：镜像、日志、Config Sync 导出文件与运行报告绝不写入数据库密码、S3 密钥或第三方 API Key；生产凭据由外部密钥管理或受控环境文件注入。

## 清理

在测试机仓库根目录核对 Compose 项目和卷，**只选对应的一条**回收本地隔离栈。删除卷会丢失本地数据，**切勿对生产卷执行 `-v` 或 `--volumes`**。确认对应项目容器与卷已移除：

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
