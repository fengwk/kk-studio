# 部署与运行

部署需要一个内嵌前端的 App、PostgreSQL 数据库和 S3 bucket。首次安装先准备数据面与运行配置，
再启动唯一 Flyway owner；日常升级复用数据面，恢复与重建由数据所有者单独批准。
本文给出构建、运行、升级与维护路径，以及隔离栈和外部 Compose 共享数据面拓扑。跨模块边界的整体模型见
[系统设计](../system-design.md)。

日常本地使用走 [deploy/local](../../deploy/local/README.md) 的 Compose 栈，隔离测试走
[deploy/test](../../deploy/test/README.md)；两者都有独立的一键入口，本文只说明它们在生产视角
下的定位，不重复其步骤。开发、质量检查和共享数据面联调流程见
[开发与测试](development-and-testing.md)。

local/test/reliability/distributed 共用的 MinIO 镜像、平台限制与 mc 构建事实统一见
[开发栈 MinIO 依赖](../../deploy/dependencies/minio-client/README.md)，这些依赖只用于开发和隔离验证。

开发与隔离 Compose 中的第三方镜像以 `tag@sha256` 固定，摘要取自对应 tag 的 OCI 多架构 index：
PostgreSQL `17-alpine`（`docker.io/library/postgres`，
`sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73`）和 Node `22-alpine`
（`docker.io/library/node`，`sha256:1314fb30ec37592d5845e5a160d522c0e680972aa534549940b8d73bde88481a`）。
Compose 中 MinIO 仍使用已记录来源的固定 digest；项目本地构建的 App 与 mc 镜像不使用第三方镜像引用。

## 首次安装

1. 准备 PostgreSQL 与可访问的私有 S3 bucket，确认数据库角色、对象存储凭据和备份策略。
2. 构建下面的 Fat JAR 或 App 镜像，配置 `prod` 数据源、S3 服务端地址与浏览器公开地址；通过 secret 提供 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD`。密码须为 8–128 个字符，不能全为空白或等于公开的测试密码 `kkstudio`。如需定制用户名，设置 `KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME`：须为 1–32 个字符，只含 ASCII 小写字母、数字和 `.`、`_`、`-`，以字母或数字开头；不设置则使用 `kkstudio`，显式留空无效。
3. 先启动唯一的 Flyway owner，初始化空库和首个管理员。用户名或密码配置非法、或未提供密码时，空库不会完成启动；查看应用启动日志中的提示。登录页预填的是可编辑的 `kkstudio`，如果定制了用户名，请替换后登录。确认能登录后，可从部署配置移除两个初始化变量；已有启用管理员时，后续启动忽略这两个变量，不改名也不重置密码。库中已有用户但没有启用管理员时，启动失败。共享数据面的其它 App 在初始化完成后启动，并关闭 Flyway；启用 Worker 的节点使用相同产物与 Plugin 集合。
4. 检查 `/actuator/health`、UI、预签名上传/下载与关键业务操作。
   需要宿主工具时再安装 Daemon，并在 Studio 确认 Environment `READY`。
5. 对外开放前完成 TLS、外部认证与 WebSocket 代理配置，见[生产部署与反向代理](#生产部署与反向代理)；
   多节点部署还需节点间 HTTPS，见[多节点内部 TLS](#多节点内部-tls)。

### 构建可运行产物

一个 Fat JAR 同时包含后端和 React 静态资源，`app` 镜像与本地栈都用它。

```bash
env JAVA_HOME="$JAVA_HOME_21" \
  mvn -B -ntp -Pdistribution -pl web -am clean package
# 执行前将 <version> 替换为根 POM 的版本
jar='web/target/kk-studio-web-<version>.jar'
test -f "$jar"
# 由运行环境注入 PostgreSQL、S3 和首次管理员凭据后启动
SPRING_PROFILES_ACTIVE=prod "$JAVA_HOME_21/bin/java" -jar "$jar"
```

`distribution` profile 在 `prepare-package` 阶段由 [web/pom.xml](../../web/pom.xml) 的
`frontend-maven-plugin` 安装 Node `v24.21.0`、npm `11.9.0` 并执行 `npm ci` 与
`npm run build`，把 Vite 产物复制到 `web/target/classes/static`，再由
`spring-boot-maven-plugin` 写入 `BOOT-INF/classes/static`。普通 `mvn test` / `mvn package`
不激活该 profile。

`clean package` 会重建 reactor 的构建产物。运行 JAR 会连接配置的数据面并按 profile 初始化，
先确认数据库、S3、Flyway owner 与 worker 的归属。

可选 Plugin 是构建期依赖，不从运行目录动态发现。把对应 artifact 以 runtime scope 加入
[`web/pom.xml`](../../web/pom.xml) 后，上面的 `-pl web -am` 会构建并把它写入 Fat JAR；
移除 dependency 并重新构建后，该 Plugin 的管理入口、调度任务、插件工具和产品能力都不存在。
顶层 `plugins` aggregator 只定义可构建模块，不决定发行物包含哪些 Plugin。
共享数据库且启用 Worker 的 App 节点必须运行同一 Fat JAR 和 Plugin 集合；改变 Plugin 依赖时先停止旧 Worker
领取新 Work、排空在途调用，再整体切换。

验证静态资源已进入产物：

```bash
"$JAVA_HOME_21/bin/jar" tf "$jar" \
  | grep -E '^BOOT-INF/classes/static/(index.html|assets/)'
curl -fsS http://127.0.0.1:8080/actuator/health
```

`server.port` 默认 `8080`，gzip 压缩开启，Actuator 只暴露 `/actuator/health`。
SPA BrowserRouter 的刷新路径由 Web app fallback 到 `index.html`，因此不需要额外的 Nginx 或前端容器。

### 运行 App 容器

App 镜像由 [deploy/local/Dockerfile](../../deploy/local/Dockerfile) 构建，也是本地栈、测试
栈、性能基线和供应链扫描共用的 Dockerfile：

| 阶段 | 内容 |
| --- | --- |
| builder | `maven:3.9.11-eclipse-temurin-21`，BuildKit Maven/npm cache，`mvn -U -Pdistribution -pl web -am -DskipTests -B -ntp clean package` |
| runtime | `eclipse-temurin:21.0.12.1_1-jre-noble`，从 Ubuntu 24.04 标准仓库安装 `ffmpeg` 和 `libheif1`，清理 apt lists；只从编译阶段复制 `kk-studio-heif-probe` 可执行文件 |
| user | `kkstudio:kkstudio`，uid/gid `10001`，`USER kkstudio` |
| process | `java -jar /app/app.jar`，`JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0` |
| health | `curl -fsS http://127.0.0.1:8080/actuator/health`，15s interval、5s timeout、60s start period、6 retries |

`HEALTHCHECK` 假设 App 自身以明文监听 `8080`；启用 `server.ssl` 后需按[多节点内部 TLS](#多节点内部-tls)调整。

builder 接受 `KK_STUDIO_BUILD_HTTP_PROXY`、`KK_STUDIO_BUILD_HTTPS_PROXY`、
`KK_STUDIO_BUILD_NO_PROXY` 和 `KK_STUDIO_MAVEN_BUILD_OPTS`；这些值只用于 build，不复制进
runtime image。应用使用 Spring Boot 管理的 Micrometer Tracing 与 OpenTelemetry bridge，
由官方 Observation 生命周期生成 span，并在指定的业务线程池和虚拟线程边界使用
`ContextExecutorService` 透传上下文；不依赖 javaagent，也不替代跨服务的 W3C `traceparent`
传播。runtime image 不含 Maven、Node 和源码。

Compose 栈中的 App 依赖 PostgreSQL 与 MinIO `healthy`，并等待一次性的 `minio-init` 成功退出
（`service_completed_successfully`）后才启动；启动期严格验证 S3 连接属性并探测 bucket 可访问性。
`minio-init` 幂等创建私有 bucket，不清空已有对象；完成后以 0 退出，没有 `healthcheck`，因此它不能作为 `service_healthy`
的目标。Storage 与 Canvas 是常驻服务，没有 disabled 503 状态。用生产 profile
运行时必须提供外部 durable 服务：

```bash
docker build -f deploy/local/Dockerfile -t kk-studio-app:production .
docker run -d --name kk-studio-app -p 127.0.0.1:8080:8080 \
  -e SPRING_PROFILES_ACTIVE=prod \
  -e 'KK_STUDIO_DB_URL=jdbc:postgresql://<pg-host>:5432/<database>' \
  -e 'KK_STUDIO_DB_USER=<user>' -e 'KK_STUDIO_DB_PASSWORD=<password>' \
  -e KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME -e KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD \
  -e 'KK_STUDIO_STORAGE_S3_ENDPOINT=http://<s3-host>:9000' \
  -e 'KK_STUDIO_STORAGE_S3_PUBLIC_ENDPOINT=https://<browser-reachable-s3-origin>' \
  -e 'KK_STUDIO_STORAGE_S3_REGION=<region>' \
  -e 'KK_STUDIO_STORAGE_S3_BUCKET=<bucket>' \
  -e 'KK_STUDIO_STORAGE_S3_ACCESS_KEY=<access-key>' \
  -e 'KK_STUDIO_STORAGE_S3_SECRET_KEY=<secret-key>' \
  -e KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY=/app/execution-exits \
  -e SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=100s \
  -v kk-studio-execution-exits:/app/execution-exits \
  --stop-timeout 120 \
  kk-studio-app:production
curl -fsS http://127.0.0.1:8080/actuator/health
```

上面只展示键名与占位值，不可原样运行；真实部署用 owner-only 环境文件或编排 secret 注入，
不要把真实密码直接写进 shell 历史或可见的命令参数。独立 `docker run` 没有 Compose 的等待链，
PostgreSQL 与已配置 bucket 必须先可达，启动失败先诊断连接而不是重建数据面。

- `KK_STUDIO_STORAGE_S3_ENDPOINT` 是服务端读写地址；`KK_STUDIO_STORAGE_S3_PUBLIC_ENDPOINT` 可选，
  面向浏览器预签名直传/直下地址（缺省或留空时回退到 `KK_STUDIO_STORAGE_S3_ENDPOINT`），
  配置时必须是浏览器可访问的 origin，服务端 `PUT`/`GET`/`HEAD`/`COPY`/`DELETE` 读写始终使用前者。
- `KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY` 指向本机退出确认 journal；必须挂载持久卷，并由单个
  Studio 实例独占（默认 `/app/.kkstudio/execution-exits`，镜像示例使用 `/app/execution-exits`）。
  在 POSIX 卷上，挂载后的目录及其中既有的 `.lock` 文件必须归应用 UID `10001` 所有，并允许应用
  将目录设为 `0700`、文件设为 `0600`；仅由 group 或 ACL 授予写权限不足。镜像已为自带目录设置属主，
  但外部挂载可能遮盖镜像目录，部署时须另外准备卷的属主与权限。它与数据库事实共同构成可重试证据，
  journal 存在本身不证明远端进程已退出，也不能替代真实 `STUDIO_EXITED` / `REMOTE_ACKNOWLEDGED` / `NOT_STARTED`。
- `prod` profile 只加载 schema baseline，不加载 dev/e2e/canvas-test 的 disposable seed；启动会在 Flyway 前拒绝混用 prod 与 disposable profiles。空库的 schema 由 Flyway 的 [`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql) 建立，migration 只由唯一 Flyway owner 执行。首个管理员的用户名和密码按[首次安装](#首次安装)中的规则配置。
- `prod` profile 的数据源只来自 `KK_STUDIO_DB_URL`/`KK_STUDIO_DB_USER`/`KK_STUDIO_DB_PASSWORD`，
  没有默认值，缺失时启动失败而不是回退到开发数据库；`SPRING_PROFILES_ACTIVE` 与
  `KK_STUDIO_STORAGE_S3_*` 核心连接属性（endpoint、region、bucket、accessKey、secretKey）同样必须显式提供，
  `KK_STUDIO_STORAGE_S3_PUBLIC_ENDPOINT` 为可选配置（缺省回退到服务端 endpoint）。

### 退出确认 journal 故障恢复

journal 写入是数据库退出确认的前置条件。磁盘满、只读或某条记录损坏时，数据库可用也不会绕过该条件。
健康文件仍可独立重放；同一 execution 的损坏文件必须修复，不能靠收到另一条回调覆盖原证明。
首次写失败的证明可能只在 Studio 进程内，**不要先重启、清空卷或删除 `.lock`**：
重启可能丢失尚未落盘的证明，删除仍在使用的锁文件则可能让两个实例同时进入同一目录。

1. 按告警中的 phase、execution ID 与失败类别定位范围，检查空间、inode、挂载是否只读，以及实际运行
   UID 对目录、`.lock` 和记录文件的属主与权限。只处理这一个实例的 journal 卷，不改数据库确认状态。
2. 对空间、挂载和权限故障，优先在保留当前进程及原目录锁的情况下恢复可写性。让内存证明先成功落盘；
   自动重试按 1/2/4/8/16/30 秒退避，不能把告警去重后的安静误认为恢复成功。
3. 对损坏或身份冲突，先经部署负责人授权备份卷、对应数据库事实和诊断证据；备份放在 journal
   目录之外并保持 owner-only，不把记录内容或凭据贴入日志、工单或仓库。需要替换文件时进入维护窗口，
   停止唯一 Studio 实例并确认其进程已退出，再操作文件。若还有仅存于内存的证明，须先按上一步持久化；
   做不到时必须明确记录重启造成的不可恢复风险。
4. 只有可信的原始备份或完整原始退出证明，才能用于恢复对应 `<executionId>.json`。核对执行身份、
   invocation、attempt、owner lease、kind、parent、target 与首次 `confirmedAt`，不能按当前时间重建，
   也不能从超时、断连或数据库中的 `UNCONFIRMED` 猜测退出。保留坏文件的备份，不覆盖其他 execution；
   恢复后为应用 UID 设置记录 `0600`、目录 `0700`，并保持同一卷只由一个实例持有。
5. 恢复原单实例服务，通过执行快照核对真实确认状态及等待它的 Join 是否推进；不变量冲突每 30 秒重新
   核对。没有可信原始证明时，不手写 JSON、直接更新数据库或删除坏文件冒充修复：可以继续保留证据等待
   有效恢复，或由用户在 Thread 已停止时显式放弃等待。`ABANDONED` 只解除等待，不表示进程已经退出。

该流程不授权自动重启、修改共享数据库或删除证据；部署操作与备份恢复由该部署的负责人执行。

## 运行配置

生产 App 使用 `SPRING_PROFILES_ACTIVE=prod`，通过 `KK_STUDIO_DB_*` 连接 PostgreSQL，
通过 `KK_STUDIO_STORAGE_S3_*` 连接对象存储。服务端 endpoint 用于读写对象，可选的 public endpoint
用于浏览器预签名上传/下载（缺省回退到服务端 endpoint）；两者对外暴露时均须可达，bucket 在 App 启动前准备好。
空库初始化只由一个 Flyway owner 执行，Worker、Plugin 集合与密钥在节点间保持一致。

真实连接与凭据由仓库外 owner-only 文件或编排 secret 注入。
Dispatcher 与 admission 上限属于启动配置，subagent 预算由运行时 SystemSettings 管理。
完整变量分类与凭据文件要求见[运行配置与凭据](#运行配置与凭据)，
对外入口要求见[生产部署与反向代理](#生产部署与反向代理)。

## 升级

部署前核对目标镜像与数据库 schema、持久 JSON、Work wire 和 Plugin 集合的兼容性，
保存当前镜像标识、运行配置与可恢复的数据备份。镜像构建成功只证明产物生成，
发布前的验证入口见[开发与测试](development-and-testing.md)。

切换前保存当前版本的 Canvas 本地草稿、确认待处理操作的结果；数据库备份不包含浏览器本地状态。在隔离的备份副本上打开已有会话和画布，并用配置导入预检查核对模型缓存档位。持久数据无法读取或配置校验失败时，先解决再切换。

目标 Schema 与现有数据库不匹配时，先停在部署前检查，由数据所有者决定是否按下文备份并从独立空库初始化。
配置同步只恢复配置，不恢复会话、空间、画布或运行历史。

从 `2.0.0` 切换到 `3.0.0` 时，V1 基线和持久执行格式已变更，须用独立空库初始化，不对原库修复 Flyway 校验值。切换前让在途 Local 回合、远端操作和 Canvas Run 结算，并保存 IDE 草稿和仍需保留的 Temp 附件。Studio 和 Daemon 也必须成套切换，详见 [Daemon 升级](environment-daemon.md#跨协议版本升级)。

模型调用要求上游返回对应协议的完整 usage；缺少整份 usage 或必需计数会以
`INVALID_RESPONSE` 失败，不会按零用量继续。发布前必须逐个核对将在生产中使用的 Provider，
脱敏 fixture 与历史探针只证明已覆盖样本，不构成对其余上游、代理或模型组合的兼容承诺。协议字段清单见 [Harness Model](../modules/harness-model.md#原生事件与流式聚合)
与[Harness Model：用量与计价](../modules/harness-model.md#协议来源)。

同版本日常升级且数据面兼容时，App 节点可以逐个替换。节点收到 SIGTERM 后先停止 claim 与本地执行准入，按物理句柄在 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT`（默认 60s）内等待本机 body 与资源结束；剩余同一总 deadline 用于中断未结束的本地 body、向 Daemon 发送 GOAWAY、释放路由租约，并移交可 reattach 的远端工具（不重发 INVOKE、在 reattach 窗口内等待终态，详见 [Harness Runtime](../modules/harness-runtime.md#processor)）。总预算默认是 `60s + 30s = 90s`，下层不得各自重新开启 30 秒；仍有物理执行或本地资源时，退出证明与日志目录锁保留到 JVM 退出。容器或进程管理器必须给足 Spring 100s 与容器 120s（例如 `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=100s`、Docker Compose `stop_grace_period: 120s`、`docker run --stop-timeout 120`），否则会被提前 SIGKILL，在途执行只能按崩溃恢复处理。不得用无界 `ExecutorService.close` 等待替代显式 deadline。由唯一 Flyway owner 完成 schema 校验/初始化，再恢复其它节点。检查健康、关键业务操作和 Daemon 重连后才结束窗口。改变 Tool catalog 时整体切换 Worker，避免不同 Plugin 集合混跑。

Flyway 校验失败时停止切换，保留原库与备份。结构调整走[空库重建与恢复](#空库重建与恢复)：先导出配置并备份，再由当前 V1 初始化目标库。

### 空库重建与恢复

数据库重构或灾难恢复只能在数据所有者批准后通过配置导出与空库重建执行：

1. 在运行中的部署“设置 → 同步”导出配置 YAML，另存 App/Daemon 镜像、运行配置与密钥文件、
   全库 dump 与 S3 业务对象；确认备份可恢复后保留原库。
2. 在安全边界新建全新的空 PostgreSQL 17/UTF8 数据库，由唯一 Flyway owner 用当前发行物初始化当前 Schema。
3. 部署 App 并指向新库。预检并导入个人配置 YAML，核对预检结果、所需凭据与 Environment 卡片配置
   （`note` 与 `daemonConfig`）。Provider 凭据及 Environment 身份需在新实例分别配置或重新绑定；会话、空间、画布、运行历史与 Blob 引用保留在原库和备份中。
4. 启动已安装的 Daemon 并验收重连；需要安装时通过 Environment 安装弹窗生成命令并在主机执行。
   受管在线更新通过已认证的控制连接执行；无法使用受管更新时需重新覆盖安装。
5. 验收健康、关键业务操作、Environment `READY` 与 Daemon 重连后再切换入口；原库、备份与镜像
   按保留策略冻结，便于回退。

结构调整应在数据所有者批准后，通过配置导出、数据库与 S3 配套备份及独立空库初始化执行。不得在已有部署或共享数据库上就地改写结构；新实例不得回填旧产品数据或清理旧对象。完成配置导入、账号与 ChatSpace 协作、附件访问以及 Environment 连接验收后再切换入口。失败时保持停写，按下节成套恢复。

## 恢复与重建

恢复前停止所有 App/Worker、preview 写入和 Daemon，等待在途操作收敛。
先验证备份摘要、可恢复性、权限、S3 对象保留范围以及匹配的镜像。
数据库与对象存储的备份应能恢复同一业务状态；仅恢复数据库不能补回已删除的对象。

已执行数据库重建时，原库以 `<db>_pre_<UTCstamp>` 冻结保留，全库 dump 另存仓库之外。
在停机窗口保留并移开当前库、让原库名空闲，再由数据库管理员恢复冻结库的连接权限与原名，
配合对应镜像、配置和 S3 数据恢复入口。也可在隔离目标用经过验证的全库 dump 恢复并验收后切换。
新库中的写入不会自动合并回冻结库，切换前由数据所有者决定其保护方式。

若目标是建立新的空数据面，按[共享数据库重建](development-and-testing.md#共享数据库重建)
先在“设置 → 同步”导出配置，执行 reset 的 `--dry-run`，确认数据范围、备份与恢复方案，
再批准停机和实际执行。初始化当前 Schema 后，通过当前用户 Config Sync 导入个人配置 YAML；配置文件不携带 Provider 凭据或 Environment 注册身份，因此须在目标实例通过凭据管理与正常绑定流程分别完成准备。
会话、空间、画布、运行历史与 Blob 引用保留在冻结库/备份中，新的入口无法直接访问它们。
管理员系统设置须通过独立 system-settings Config Sync 流程迁移；目标实例的 `backendNetwork`（包括 `allowedPrivateDestinations` 出站 allowlist 和代理）保持本地现值。Plugin 认证秘密与部署级配置另行准备。ComfyUI/OpenCLI 启用配置在配置保存、Config Sync 预检/应用及运行时装配时执行出站目标校验；OpenCLI 连接检查也校验目标。部署须按需在目标实例 allowlist 中放行 ComfyUI/OpenCLI 的精确主机名或地址网段。结构调整仅允许通过配置导出备份后由数据所有者授权重建，严禁在已有部署或共享数据库上就地执行未授权改动。
reset 不删除 S3 对象；这些对象仍受备份恢复策略保护，不能凭新库无引用就清理。

验收完成且确认备份可恢复后，可用 `reset-database.sh --cleanup-snapshots --dry-run`
预览，再用 `--cleanup-snapshots` 确认删除目标库的全部冻结快照。默认重建不自动清理；
清理包括最新快照，删除后无法直接切回重建前的数据库。连接与范围见[清理冻结快照](development-and-testing.md#清理冻结快照)。

## 生产部署与反向代理

Studio 的登录与资源授权由应用处理。向局域网或公网暴露前，必须在外部入口配置 TLS 和访问控制；
容器本身保持 `127.0.0.1` 或内部网络绑定，由反向代理承担对外职责。

### Studio 与 IDE origin

Studio 与 IDE 使用不同 origin：HTTPS 部署将 IDE 配置为与 Studio 不同、但同站的 hostname（例如 `https://studio.example.com` 与 `https://ide.example.com`）；仅供局域网使用的 HTTP 部署使用同一主机的不同端口（例如 Studio `http://studio.lan:8080`、IDE `http://studio.lan:8081`）。两者都由 `KK_STUDIO_IDE_ORIGIN`（Spring 属性 `kk-studio.ide.origin`）指定 IDE origin，只填写 scheme、host 和可选端口，不带路径；该值须符合当前 Studio scheme 的对应拓扑。未配置或对当前 Studio origin 无效时，打开视图返回 `IDE_ORIGIN_UNAVAILABLE`。

代理须分别为 Studio 和 IDE 外部地址提供入口，并把两者转发到 App。原样传递浏览器 `Origin` 和外部 `Host`，移除客户端提供的 `Forwarded` 与 `X-Forwarded-*`，再按各自外部地址设置可信的 `X-Forwarded-Proto`、`X-Forwarded-Host` 和 `X-Forwarded-Port`。不要把 IDE hostname/port 改写成 Studio 的 origin；Studio 登录、退出、非 GET/HEAD API 与浏览器 WebSocket 握手仍须携带唯一且有效、精确匹配 Studio 外部 origin 的 `Origin`。

LAN HTTP 的本地 Compose 示例以 `KK_STUDIO_IDE_PORT`（默认 `8081`）将第二个宿主端口映射到 App 的 `8080`，并将 `KK_STUDIO_IDE_ORIGIN` 默认设为 `http://127.0.0.1:<IDE port>`；该映射默认只绑定 loopback。局域网客户端需要通过受控反向代理，或将 `KK_STUDIO_APP_HOST` 设为可达的宿主接口，并将 IDE origin 设为 `http://<Studio 主机名或 IP>:<IDE port>`。HTTP cookie 不按端口隔离，因此此拓扑不提供与独立 HTTPS hostname 相同的 cookie 隔离。

反向代理需要覆盖以下流量：

| 流量 | 端点 | 要求 |
| --- | --- | --- |
| Studio UI 与 REST API | Studio origin 的全部路径，含 SPA 深层路径 | 透传到 App `8080`；App 自行返回 `index.html` fallback |
| Environment Daemon gateway | Studio origin 上的 `/ws/daemon?environmentId=<UUID>` | 透传 WebSocket 与只读路由提示；承载 Noise IK Mux 注册与控制流 |
| 浏览器 Mux WebSocket | Studio origin 上的 `/ws/client` | 透传 WebSocket；`events` 流承载应用事件，断线后客户端靠 REST snapshot 重新同步，并以新连接身份登记 IDE 使用证明 |
| IDE 工作台静态资源 | IDE origin 上的 `/ide-static/<codeServerVersion>/lib/vscode/...` | 透传普通 HTTP；资源版本来自打包的 managed-runtime 清单，只需 GET/HEAD |
| IDE 视图 HTTP | IDE origin 上的 `/ide/{environmentId}/{viewId}/...` | 透传普通 HTTP 并保留路径、query、Host 与浏览器 `Origin`；IDE 路由不要求 WebSocket upgrade |

以上对外入口中只有 `/ws/daemon` 与 `/ws/client` 需要 WebSocket upgrade；多节点内部入口另见[多节点内部 TLS](#多节点内部-tls)。

### IDE 浏览器会话与 Cookie

`prod` profile 启用 `server.forward-headers-strategy=framework`，因此 Studio 与 IDE 入口的代理都必须按对应外部地址正确设置可信的 `X-Forwarded-Proto`、`X-Forwarded-Host` 和 `X-Forwarded-Port`，否则 origin 校验、重定向与 cookie 属性会使用内部地址或端口。IDE bootstrap 消费一次性入口票据后设置 `kk_ide_session`：Path 限定到 `/ide/{environmentId}/{viewId}/`，带 `HttpOnly; SameSite=Strict`，HTTPS 请求还带 `Secure`，随后以 303 跳转到该视图的 `/?workspace=...`。版本化工作台静态资源从 `/ide-static/<codeServerVersion>/lib/vscode` 提供；版本清单缺失或无效时该静态资源入口不可用。

Studio 页面携带 cookie 请求 IDE origin 的 `/ide/{environmentId}/{viewId}/__ide/session`：GET 只探测，POST 续期；请求必须带唯一 `Origin`，且精确匹配该 IDE 会话所绑定的 Studio origin。成功响应只向该精确 origin 返回 `Access-Control-Allow-Origin`，并设置 `Access-Control-Allow-Credentials: true`，不使用通配 origin。

预签名 URL 与浏览器 WebSocket 也是部署时易错处：预签名 URL 要求浏览器可访问实际地址（配置 `KK_STUDIO_STORAGE_S3_PUBLIC_ENDPOINT` 时使用该 origin，否则回退到 `KK_STUDIO_STORAGE_S3_ENDPOINT`）；终止 `/ws/client` 浏览器 WebSocket 的代理需启用 `permessage-deflate`，Daemon 与 Studio 之间的 WSS 传输不协商压缩扩展（见 [Environment Daemon 安装与运行](environment-daemon.md)）。

Studio 登录 cookie 随请求 scheme 选择名称：HTTPS 使用 `__Host-studio_session`，HTTP 使用 `studio_session`。认证只接受当前 scheme 对应名称的单个 cookie；若该名称重复，请求按未认证处理。LAN HTTP 的第二个端口是浏览器源边界，不是 cookie 边界。普通 LAN HTTP 下 IDE 核心工作台可用，但 Service Worker、Webview 和剪贴板读取需要可信 HTTPS 或 localhost。

## 隔离栈与可靠性栈

以下栈都使用各自的 Compose project name、network 和 named volume，清理命令只影响本 project。
它们使用固定的 disposable 凭据，只用于本机验证，不代表生产配置。栈的完整契约与手工命令由本文
持有，开发文档只保留运行入口与联调约束。

### [`deploy/test`](../../deploy/test/README.md)：Canvas/Storage 离线栈

`kk-studio-canvas-test` project 提供 PostgreSQL、MinIO、HTTP mock 与可选的 App，用于 Canvas
Resource、fake Function、OpenCLI fake Hub adapter 和离线工作区 smoke。内置 fake Hub 只接受合成单 Bearer，
各受保护端点严格校验；offline smoke 经统一插件配置与 secret API 初始化。bucket 由一次性的
`minio-init` 容器创建，App 以 `service_completed_successfully` 等它成功退出；不启用 App 时没有
这个依赖条件，smoke 只等待常驻服务 `healthy`，再显式 `compose run --rm` 执行同一份初始化：

```bash
./scripts/dev/verify/smoke/offline-workspace.sh
./scripts/dev/verify/smoke/offline-workspace.sh --with-app
```

完整步骤、mock routes 与真实 Seedance prepare-only 边界见
[deploy/test/README.md](../../deploy/test/README.md)。
基础模式检查容器、PostgreSQL、bucket 与 mock；`--with-app` 增加 Blob、Canvas revision/typed command、
fake Function 与工作区的应用契约检查。一次运行的通过范围以退出状态和实际诊断为准。

### [`deploy/distributed`](../../deploy/distributed)：双节点零 App-to-App 网络栈

Compose project `z0-distributed-stack` 是免费 mock 拓扑：默认不调用 Provider 或读取宿主 Provider 凭据；App 镜像复用
[deploy/local/Dockerfile](../../deploy/local/Dockerfile)，Daemon 镜像复用
[deploy/reliability/daemon.Dockerfile](../../deploy/reliability/daemon.Dockerfile)，HTTP mock 直接挂载
[`deploy/test/mock`](../../deploy/test/mock)。栈在自身内部生成临时 CA 与 TLS 证书，Daemon、TLS ingress 和 App 使用同一信任链；不需要在启动前准备外部 HTTPS 入口或卡片根。

```bash
./scripts/dev/verify/e2e/distributed.sh up [--skip-build]
./scripts/dev/verify/e2e/distributed.sh status
./scripts/dev/verify/e2e/distributed.sh verify       # 静态拓扑校验，不启动容器
./scripts/dev/verify/e2e/distributed.sh tls-ca       # 查看本次栈的临时 CA
./scripts/dev/verify/e2e/distributed.sh down --volumes
```

运行前安装前端依赖（包括 browser relay 所需的链接包），并为 TLS truststore 设置 JDK 21：

```bash
npm --prefix frontend ci
export JAVA_HOME=/usr/local/opt/jdk21
```

`node-a-db`、`node-b-db`、`daemon-a`、`daemon-b`、`daemon-c` 都是 `internal: true`，没有任何网络同时包含 App-A 与 App-B。App 的普通 HTTP API 只绑定 loopback（默认 app-a `18082`、app-b `18083`；PostgreSQL `15433`、MinIO `19001`、mock `18090`）；独立 TLS ingress 也只绑定 loopback，HTTPS 默认端口为 `18482` 与 `18483`。`daemon-ingress` 在隔离网络间转发 HTTPS，不建立 App-A 到 App-B 的通用网络路径。两个 App 共享同一 PostgreSQL database 与 MinIO bucket；Daemon 的卡片与工作区位于各自独立的 named volume，应用退出确认目录也使用 named volume。

启动器先启动两个 App 与 TLS ingress 并等待 health，再初始化私有 workspace。共享绑定助手通过 App 查找或创建 `distributed-a`、`distributed-b`、`distributed-c` 环境，为各自签发一次性绑定码，并通过标准输入交给 Daemon 镜像内的真实 `kk-cli daemon bind`；绑定码不作为命令参数或环境变量传递，也不打印 REST 响应或绑定码。A 经 app-a 的 `https://daemon-ingress:8441` 绑定，B 经 app-b 的 `https://daemon-ingress:8442` 绑定，C 经 app-a 的 `https://daemon-ingress:8443` 绑定。随后启动三个 Daemon 并等待环境 READY。`--skip-build` 跳过 App/Daemon 镜像构建；MinIO client 镜像仅在本机缺失时构建。`down --volumes` 同时清除本栈临时 TLS 文件。

两节点配置 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT=10s`、`KK_STUDIO_HARNESS_DISPATCHER_LEASE_DURATION=10s`、`SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=100s` 与 `stop_grace_period: 120s`。受控故障注入命令包括 `disconnect-db-a` / `reconnect-db-a`、`stop-app-a` / `stop-app-b`、`start-app-a` / `start-app-b`、`kill-app-a` / `kill-app-b` 与 `restart-daemon-c`。内部节点路由通过独立的 TLS 监听端口转发签名请求，不发布到宿主机；租约代次用于区分接管前后的路由。

[`scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh) 的 `--distributed` 通过该入口启停栈，并在退出时执行 `down --volumes` 清理。手工运行结束后也使用 `down --volumes` 删除数据库、MinIO、Daemon workspace 与应用卷，并清除栈临时 TLS 文件。

### [`deploy/reliability`](../../deploy/reliability)：App + Environment Daemon

`kk-studio-reliability` project 运行 `e2e` profile 的 App 与容器内 Daemon，用于 Environment 工具隔离、S3 和显式可靠性矩阵。可靠性网络是 `internal: true`；App 的 HTTP API 默认通过 loopback `RELIABILITY_APP_PORT=18091` 暴露，TLS ingress 默认通过 loopback `RELIABILITY_INGRESS_PORT=18443` 暴露，MinIO 使用 `RELIABILITY_MINIO_PORT=19002`。Daemon 使用栈内临时 CA 与 TLS ingress，不需要宿主预先配置受信 HTTPS 入口或提供预绑定卡片。

```bash
export JAVA_HOME=/usr/local/opt/jdk21
./scripts/dev/verify/reliability/stack.sh up [--skip-build] [--sync-minimax]
./scripts/dev/verify/reliability/stack.sh status
./scripts/dev/verify/reliability/stack.sh inspect
./scripts/dev/verify/reliability/stack.sh logs postgres app workspace-init daemon
./scripts/dev/verify/reliability/stack.sh tls-ca
./scripts/dev/verify/reliability/stack.sh down --volumes
```

`stack.sh up` 在容器内准备 named `/workspace` volume，用 Daemon 镜像内的真实 `kk-cli daemon bind` 绑定 Studio 中的 Environment，再启动 Daemon 并等待 App health 与 Environment READY。绑定码通过 stdin 交给 CLI，不作为命令参数或环境变量传递，不打印 REST 响应或绑定码。默认不读取或同步 Provider 凭据；只有显式给出 `--sync-minimax` 且提供 `TEST_MINIMAX_*` 凭据时才同步 MiniMax。`--skip-build` 跳过 App/Daemon 镜像构建。`down --volumes` 删除该 Compose project 的数据卷并清理临时 TLS 文件，完成整个隔离栈的清理；不用于清理其它项目。

`inspect` 检查栈声明的隔离、服务状态、named workspace volume 与 Environment READY。它不是对所有容器内运行时行为、所有 OS 服务集成或完整生产链路的验收。可靠性栈的用例与定向 smoke 只覆盖各自明示范围。

向 Daemon named volume 写入跨仓基线是独立的显式操作，必须给出 clean Git worktree：

```bash
PI_ANCHOR=/path/to/pi \
PI_BASE_ANCHOR=/path/to/pi-base \
  ./scripts/dev/verify/reliability/stack.sh snapshot
```

可靠性栈与 Agent 矩阵的运行入口见
[开发与测试](development-and-testing.md#隔离栈与真实-agent-矩阵)。

## 运行配置与凭据

| Stack/用途 | 责任组 | 典型变量 |
| --- | --- | --- |
| local | host mapping/database/S3/profile | `KK_STUDIO_APP_*`、`KK_STUDIO_PG_*`、`KK_STUDIO_S3_*`、`KK_STUDIO_STORAGE_S3_*`、`KK_STUDIO_SPRING_PROFILES_ACTIVE` |
| local | Harness dispatcher/runtime | `KK_STUDIO_HARNESS_DISPATCHER_*`、`KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT` |
| App 容器停止预算 | shutdown/SIGTERM | `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE`（默认部署模板 100s）、Compose `stop_grace_period` / `docker run --stop-timeout` 120s；Harness 总 deadline 默认 `60s + 30s` |
| local/test/reliability/distributed/prod App | execution-exit journal | `KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY`（每个 App 实例独立持久卷） |
| 生产 App 节点 | prod 数据面与异步执行 | `KK_STUDIO_DB_*`、`KK_STUDIO_STORAGE_S3_*` |
| 本机 preview | 外部数据面配置文件 | `SHARED_PREVIEW_ENV_FILE` 指向的文件内的同一组 `KK_STUDIO_DB_*` / `KK_STUDIO_STORAGE_S3_*` |
| local App | admission | `KK_STUDIO_MODEL_MAX_CONCURRENCY`、`KK_STUDIO_TOOL_MAX_CONCURRENCY`；Compose 传入容器，默认分别为 16、64 |
| App 自定义部署 | admission | `KK_STUDIO_MODEL_MAX_CONCURRENCY`、`KK_STUDIO_TOOL_MAX_CONCURRENCY`；subagent 并发上限由运行时 SystemSettings 的 `aiRuntime.subagent*` 持有 |
| production with authenticated Plugin | resource staging bounds | `KK_STUDIO_PLUGINS_RESOURCE_CONNECT_TIMEOUT`、`KK_STUDIO_PLUGINS_RESOURCE_REQUEST_TIMEOUT`、`KK_STUDIO_PLUGINS_RESOURCE_UPLOAD_TIMEOUT`、`KK_STUDIO_PLUGINS_RESOURCE_MAX_BYTES`、`KK_STUDIO_PLUGINS_RESOURCE_TEMP_DIRECTORY` |
| test | ports/build/mock | `CANVAS_TEST_*` |
| test | S3/media/fake runtime | `KK_STUDIO_STORAGE_S3_*`、`KK_STUDIO_STORAGE_MEDIA_*`、`KK_STUDIO_CANVAS_FUNCTION_FAKE_ENABLED`（仅测试栈使用；生产部署不得设置） |
| distributed | node identity/ports | `DISTRIBUTED_*` |
| reliability | stack identity/ports | `RELIABILITY_APP_PORT`、`RELIABILITY_INGRESS_PORT`、`RELIABILITY_MINIO_PORT`、`RELIABILITY_ENV_NAME` |
| supply-chain | reports/images/cache/network | `SUPPLY_CHAIN_REPORT_ROOT`、`SUPPLY_CHAIN_APP_IMAGE`、`SUPPLY_CHAIN_DAEMON_IMAGE`、`SUPPLY_CHAIN_MAVEN_BUILD_OPTS`、`SUPPLY_CHAIN_TRIVY_CACHE_VOLUME`、`SUPPLY_CHAIN_TRIVY_NETWORK`、`TRIVY_SKIP_DB_UPDATE` |
| 显式真实模式 E2E（`--real` / `--real-model <idSuffix>`） | 仅宿主 credential 同步；`--real` 默认使用全部四组，指定模型时只使用对应 pair | `TEST_GOOGLE_*`、`TEST_OPENAI_RESPONSES_*`、`TEST_ANTHROPIC_*`、`TEST_OPENAI_*` |
| reliability Agent 矩阵 | 仅宿主 credential 同步 | `TEST_MINIMAX_BASE_URL`、`TEST_MINIMAX_API_KEY` |
| 显式 Seedance prepare-only | 确认与外部 Hub/workspace | `RUN_REAL_SEEDANCE_PREPARE_SMOKE=1`、`OPENCLI_HUB_BASE_URL`、`SEEDANCE_WORKSPACE_ID`、`OPENCLI_API_KEY`、可选 `OPENCLI_HUB_INSTANCE_ID` / `SEEDANCE_PREPARE_SMOKE_PROMPT`；另需唯一参数 `--confirm-prepare-only`，见 [deploy/test](../../deploy/test/README.md#真实-seedance-prepare-only-边界) |

Dispatcher 与 Admission 上限是启动配置，不由 SystemSettings editor 修改。
Canvas Function runtime 变量也只在启动期读取。

凭据边界：

- [.dockerignore](../../.dockerignore) 与 [.gitignore](../../.gitignore) 排除 `.env`、key/cert/
  credential 文件、`credentials*`、service account JSON 和 `secrets/`。
- 本机 preview 的外部数据面配置是仓库之外的 owner-only 文件（模板见
  [scripts/dev/shared-preview.env.example](../../scripts/dev/shared-preview.env.example)）：[scripts/dev/app.sh](../../scripts/dev/app.sh)
  只按 `KEY=VALUE` 字面量解析白名单键，不做 shell 求值、不把值放进命令参数或日志，权限过宽、
  属主不符、符号链接、未知键或值缺失都直接失败。
- local/test/reliability/distributed 的固定 PostgreSQL 与 MinIO 凭据只属于 disposable compose；
  宿主绑定地址一旦改为非 loopback，就必须显式覆盖这些默认值。
- [`scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh) 只在显式真实模式时读取宿主 credential：`--real` 默认读取全部四组完整 pair，
  `--real-model <idSuffix>` 只读取所选模型对应的一组，并经 HTTP 写入各自专用 database；credential 不进入 Compose environment、Dockerfile、image layer、
  backend/Daemon command 或报告。reliability 栈独立使用 `TEST_MINIMAX_BASE_URL`/`TEST_MINIMAX_API_KEY`。
- 各测试栈的 registration token 是栈内隔离配置；`NVD_API_KEY` 只由供应链脚本写入临时
  mode `600` 的 Maven settings，二者都不进 command line、POM、image 或报告。
- Plugin 凭据与 Provider 密钥以明文保存在数据库中，需用数据库访问控制和加密备份保护。
  日常 API 返回脱敏投影。个人 Config Sync 文件不含 Provider 凭据或 Environment 注册令牌摘要；需要在目标实例另行配置。系统设置由管理员独立导出，目标实例的出站设置保留本地配置。Plugin 秘密在目标环境单独录入。
- Plugin 资源端口只在需要时接受外部内容：会话资源下载以调用方的 Harness Thread 归属授权，
  远端媒体暂存只使用 HTTPS，不自动跟随重定向，且按下文的 Backend 目的地策略校验全部 DNS 答案。
  默认只允许公网目标；私网目标需要管理员显式放行。暂存受默认 `256MiB` 与 `1GiB` 硬上限的字节预算约束，
  并在成功后立即删除临时文件。放宽 `KK_STUDIO_PLUGINS_RESOURCE_MAX_BYTES`、放行私网目标或让
  `KK_STUDIO_PLUGINS_RESOURCE_TEMP_DIRECTORY` 落到共享卷都会直接扩大该端口的暴露面，
  应作为部署变更评审。

构建代理与运行代理独立。App image build 支持
`KK_STUDIO_BUILD_HTTP_PROXY`、`KK_STUDIO_BUILD_HTTPS_PROXY`、`KK_STUDIO_BUILD_NO_PROXY` 和
`KK_STUDIO_MAVEN_BUILD_OPTS`；[scripts/dev/verify/smoke/offline-workspace.sh](../../scripts/dev/verify/smoke/offline-workspace.sh) 与
[scripts/dev/verify/performance/run.sh](../../scripts/dev/verify/performance/run.sh) 会从宿主 proxy 变量生成 build 参数，
离线 smoke 对可解析的 HTTP(S) proxy 默认使用 host build network，performance 则只自动处理
loopback proxy。供应链镜像扫描从宿主 `HTTP(S)_PROXY`/`ALL_PROXY`/`NO_PROXY`（含小写）生成 App 镜像的
build 参数，并在设置 `SUPPLY_CHAIN_MAVEN_BUILD_OPTS` 时把它作为 `KK_STUDIO_MAVEN_BUILD_OPTS` 一并传入；
报告中的这些值会被脱敏。这些 build 参数不会自动进入 App/Daemon runtime。

Backend 的运行网络策略在 **系统设置 → 网络**（`backendNetwork`）保存，分为目的地 allowlist 与代理设置。管理员使用 `allowedPrivateDestinations` 配置逗号分隔的精确主机名或 CIDR，授权需要访问的私网目标；未列出的私网、loopback、link-local 与特殊 IP 默认拒绝。规则不因用户配置或 Config Sync 而扩大。Provider/模型与服务端 Plugin 出站请求校验目标的全部 DNS 答案，并将连接固定到同次解析中已校验的地址。

`proxyUrl` 配置一个无认证 HTTP 代理地址 `http://host:port`；HTTPS 请求通过 CONNECT。地址留空即强制直连，不继承宿主环境变量。保存后新发起的 Backend HTTP 请求使用新设置，无需重启；在途请求和响应流继续完成。不支持 SOCKS、代理认证或 TLS 到代理；代理失败不会自动改为直连。`noProxyHosts` 是独立的路由绕过规则，用逗号分隔，支持主机、域名后缀、IP、可选端口、`*` 与 IPv4/IPv6 CIDR，例如 `localhost,127.*,::1,192.168.0.0/16,minio,*.internal`；CIDR 只按目标 URL 中的数值 IP 逐位匹配，不为域名解析 DNS。

Provider、ComfyUI、OpenCLI 与 Mavis API 需要直连；设置代理时，为这些目标配置 `noProxyHosts`。绕过代理不等于放行私网目的地。Media staging 的远端 GET 与预签名 Storage PUT 可直连，也可经固定到已校验 IP 的 HTTP CONNECT 隧道；私网 Storage 同样需要管理员放行。多节点代理地址必须对每个节点可达，容器里的 `127.0.0.1` 不是宿主机。相关 HTTP 请求不自动跟随重定向，目标只做策略校验，不联系或转发凭据。

Daemon 的运行代理不来自该设置：每张卡片使用自己的 `daemonConfig.proxyUrl`，`null` 表示明确直连；
Bash、LSP、code-server 与 IDE 终端保留宿主真实代理环境，不被卡片代理改写。安装/覆盖下载继承执行时的
宿主代理环境，在线更新作业只构造本次下载所需的代理变量。详情见
[Environment Daemon](environment-daemon.md#网络代理)。
浏览器直传/下载以及 Hub、ComfyUI 自身的外部请求由各自的网络配置决定。

## 清理

先使用保留数据的停止命令。带 `-v` / `--volumes` 的命令没有额外确认提示，只能在确认对应栈
全部数据可丢弃后执行；不能用来修复生产认证、Flyway 校验或健康 S3 的连接问题。

```bash
# local：停止并保留数据；第二条额外删除 PostgreSQL、MinIO 与 execution-exit journal
docker compose -f deploy/local/compose.yaml down
docker compose -f deploy/local/compose.yaml down -v

# test：停止并保留数据；第二条额外删除 PostgreSQL/MinIO/execution-exit volumes
COMPOSE_PROFILES=app docker compose -p kk-studio-canvas-test -f deploy/test/compose.yaml down --remove-orphans
COMPOSE_PROFILES=app docker compose -p kk-studio-canvas-test -f deploy/test/compose.yaml down -v --remove-orphans

# distributed：停止并保留数据；第二条删除 PG/MinIO/daemon workspace/execution-exit volumes
./scripts/dev/verify/e2e/distributed.sh down
./scripts/dev/verify/e2e/distributed.sh down --volumes

# reliability：保留或删除 PostgreSQL/MinIO/workspace/execution-exit named volumes
./scripts/dev/verify/reliability/stack.sh down
./scripts/dev/verify/reliability/stack.sh down --volumes

# 确认宿主端口
ss -ltnp | grep -E ':8080|:5432|:9000|:15432|:15433|:18082|:18083|:18088|:18089|:18090|:18443|:18482|:18483|:19000|:19001|:19002|:18091' || true
```

`down` 保留 named volume，`down -v` / `--volumes` 删除它并让下次启动重新执行 Flyway 与
bucket 初始化。离线 smoke、性能入口及 E2E `--distributed` 会自动删除各自测试栈的数据，
执行前也必须确认同名 project 是可丢弃环境。清理命令只作用于对应 Compose project，不影响其它 project 的容器、network 或
volume。任何 app、database、MinIO、mock、Daemon `READY` 或 smoke 失败都应保留诊断并进入失败
路径，而不是把未验证的服务交给上层脚本。

## 外部 Compose 与共享数据面拓扑

本仓库只发布产物与脚本，生产环境可由外部 Compose 项目运行应用，由反向代理或 Gateway 承担对外路由；开发联调不需要第二个服务节点，也不需要容器内包含源码或构建工具链：

| 边界 | 职责 |
| --- | --- |
| 本仓库 | 应用镜像 [`deploy/local/Dockerfile`](../../deploy/local/Dockerfile)、[发布工作流](../../.github/workflows/docker-publish.yml)、外部 Compose 引用的变量名与 Daemon 发布物 |
| 外部 Compose 编排 | `kk-studio-app` 容器、共享 PostgreSQL/S3 连接、私密环境变量注入、反向代理接入 |
| 对外入口代理 | `studio.example.com` 的 HTTP/WebSocket 路由和访问控制 |

### 镜像与运行职责

App 镜像只有一个：[deploy/local/Dockerfile](../../deploy/local/Dockerfile) 构建的 Fat JAR 镜像
（内嵌前端），运行时不包含源码、Maven、Node 或凭据。`dev` 与 `main` 发布同一个镜像，只有可变
tag 不同：

| 分支 | 可变 tag | 用途 |
| --- | --- | --- |
| `dev` | `<namespace>/kk-studio:dev` | 开发联调：push 后直接发布，不自动执行完整仓库门禁，需调用方另行验证 |
| `main` | `<namespace>/kk-studio:main` | 稳定版本：通过完整仓库门禁后发布 |

单节点生产拓扑只运行一个 App 容器 `kk-studio-app`，以 `prod` profile 常驻：
它承担共享数据库唯一的 Flyway owner 与 Harness worker，Thread/Model/Tool 的异步执行都发生在这里。
容器数量与入口域名由外部部署管理，本仓脚本不校验外部实际拓扑。日常升级手段
是替换镜像 tag 并重启容器，而不是在容器内改源码，因此容器不挂载源码工作区、Maven/npm cache
或 `gh` 配置。外部 Compose 还必须为 App 挂载独立的持久卷到
`KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY`（例如 `/app/execution-exits`），保证挂载后的 POSIX 目录及既有
`.lock` 文件归应用 UID `10001` 所有，并允许应用设置目录 `0700`、文件 `0600`；仅 group 或 ACL 可写不足，
镜像自身的 `chown` 也不代替挂载卷的初始化。该卷不与任何其它 Studio 实例共享，保存退出确认 journal
供重启后重放，但 journal 存在本身不是宿主进程已退出的证明。首次新增 bind mount 不会搬运旧容器内的 journal；
停机预算按[升级](#升级)的 deadline 配置。

镜像创建了 UID/GID `10001` 可写的 `/app/logs` 与 `/app/execution-exits`，日志由 Platform 的
[`logback-spring.xml`](../../platform/runtime/src/main/resources/logback-spring.xml) 与运行环境共同配置。
排查时先看 `docker logs kk-studio-app` 与实际日志配置；控制台只有 JVM 或启动横幅不代表没有应用错误。
需要跨容器替换保留日志时，由外部 Compose 为日志目录设置持久挂载与 UID/GID `10001` 的写权限；
首次挂载不会自动迁移旧容器里的文件，需在替换前另行保存。
共享 PostgreSQL 与 S3/MinIO 已在各自容器持久化；App 的媒体转码与上传暂存目录仍是可清理的临时空间，
不应挂成跨容器重启保留的数据卷。

当同一数据库运行多个 App 时，每个节点必须配置其它节点可达的 `kk-studio.cluster.internal-url`（强制 `https`，
见[多节点内部 TLS](#多节点内部-tls)）和相同的 `kk-studio.cluster.secret`。节点默认每 15 秒续租
`cluster_node` 与 `realtime_subscription`，租约 45 秒过期。调整时，将 `kk-studio.cluster.heartbeat-interval`
设为至少 1 毫秒，且短于 `kk-studio.cluster.node-lease`。
只有某个 Thread 在其它节点存在有效订阅时，该 Thread 的普通 realtime 才写 NOTIFY。正常退出删除本节点订阅，
异常退出由租约到期收敛；未配置内部 origin/secret 的节点保持单节点模式，不登记订阅，也不发布 realtime NOTIFY。
节点优雅退出时先停止新 claim 与本地执行准入，按物理句柄在 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT`（默认 60s）内排空本机执行，再用同一总 deadline 的剩余预算向远端 Daemon 发送 GOAWAY、释放环境路由租约、移交可 reattach 的远端工具并 release 对应 TOOL Work；接手节点不重发 INVOKE，只在 reattach 窗口内等待终态（详见 [Harness Runtime](../modules/harness-runtime.md#processor)），最后反注册节点并清理订阅。总预算默认 `60s + 30s`，仍有物理执行或本地资源时退出证明与 journal 锁保留到 JVM 退出。

### 多节点内部 TLS

节点间流量强制 HTTPS：`kk-studio.cluster.internal-url` 一旦配置就必须是 `https` origin，写成 `http` 或其他
scheme 时应用启动失败，错误信息指出该配置项与 `https` 要求；`cluster_node` 中登记的非 https origin
不产生跨节点路由。证书主机名必须覆盖其他节点实际使用的 internal-url 主机，否则内部请求与 WebSocket 转发
都因主机名不匹配失败。

节点自身提供 https 有两条路径，二者都不改变内部签名与路由语义：

1. 应用终结 TLS：先用 `spring.ssl.bundle.pem.<name>.keystore.certificate` 与
   `spring.ssl.bundle.pem.<name>.keystore.private-key` 声明证书与私钥，再用 `server.ssl.bundle=<name>`
   指向该 bundle；此时 App 监听端口只接受 HTTPS。
2. 代理终结 TLS：每个节点的代理在本机终结 TLS，再通过专用本地链路转发到该节点的 App；不要让解密后的流量跨节点或暴露 App 的明文端口。`internal-url` 指向代理的 HTTPS origin。代理需要支持 WebSocket Upgrade，保留内部请求的方法、路径、查询和认证头，并传递可信的外部 HTTPS scheme 与 authority。

节点通过目标节点的 `internal-url` 拨号 `/ws/cluster`，不使用 JVM 默认代理或后端代理设置。该连接复用[具名 RPC、`relay` 和 `ide-http` 流](../modules/web.md#节点间转发)。
发起方向（本节点调用其他节点）的信任由 `kk-studio.cluster.ssl-bundle` 决定：设置时这些客户端共用该 bundle 的
SSLContext（通常是包含集群 CA 的信任材料，PEM 形式为
`spring.ssl.bundle.pem.<name>.truststore.certificate`），留空时使用 JVM 默认信任库，指定的 bundle 名不存在时
启动失败。该 bundle 可与 `server.ssl.bundle` 同名也可不同名：`server.ssl` 只影响本节点监听端口，
`kk-studio.cluster.ssl-bundle` 只影响本节点发起的内部请求，两个方向必须各自可用；证书不受信或主机名不匹配时
内部请求直接失败，不改投其他节点，也不回退明文。

镜像自带的 `HEALTHCHECK` 探测 `http://127.0.0.1:8080/actuator/health`，启用 `server.ssl` 后该探测随端口一起失效。
此时由外部编排覆盖为等价的 HTTPS 探测，例如
`curl -fsS --cacert /run/secrets/cluster-ca.pem --resolve node-a.example.com:8080:127.0.0.1 https://node-a.example.com:8080/actuator/health`，
其中主机名取自该节点的证书；选择代理终结 TLS 时 App 容器内仍是明文回环，原探测继续有效。

### 本机 preview 与共享数据面

前端与同步 API 的日常开发可在开发机上进行：[scripts/dev/shared-preview.sh](../../scripts/dev/shared-preview.sh)
连接远端部署已有的 PostgreSQL/S3 启动已打包的 Backend 与 Vite/HMR。它读一份 owner-only 配置文件
（endpoint 与凭据，模板见
[scripts/dev/shared-preview.env.example](../../scripts/dev/shared-preview.env.example)），强制
`SPRING_PROFILES_ACTIVE=prod`、`SPRING_FLYWAY_ENABLED=false` 和
`KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false`：schema 只由远端部署的唯一 Flyway owner 演进，
异步 Harness Work 只在远端 Worker 节点执行，本机进程只是同步 HTTP 面。Backend 默认监听
`127.0.0.1:18080`，Vite/HMR 默认监听 `127.0.0.1:5173`；配置文件的权限要求、键白名单与失败
边界见[开发与测试](development-and-testing.md#本机-preview-的外部数据面)。

Environment Daemon 安装在提供工具能力的目标主机。通过 HTTPS 打开 Studio，在 Environment 卡片的安装弹窗选择目标 OS，复制命令并在目标主机运行；回到 Studio 确认「已连接」。安装器将 Studio origin 绑定到本地卡片，Daemon 使用该 origin 的 `/ws/daemon` 建立连接。地址变更后，从新地址复制同一卡片的安装命令并在原主机运行。入口鉴权、更新和卸载见 [Environment Daemon 安装与运行](environment-daemon.md)。

### 发布产物与凭据边界

[`.github/workflows/docker-publish.yml`](../../.github/workflows/docker-publish.yml) 在推送
`main` 或 `dev` 时先检查仓库版本、文档与敏感数据；`main` 随后并行执行全仓 Java/脚本、
Frontend 与五平台 Daemon 门禁，再发布 `<namespace>/kk-studio:main`。Java 验收构建的发行 Fat JAR
包含前端，并经启动检查；镜像只从同 run、同 SHA 且通过版本和摘要校验的 artifact 装配，
不重新构建源码。推送 `dev` 时不执行这组重门禁，仍从源码构建并发布同一个 Dockerfile 的
`<namespace>/kk-studio:dev`，不能把镜像成功当作全量验收通过。需只验收不发布时可显式使用
`workflow_dispatch` 的 `validate_only=true`，操作见[CI 验证](development-and-testing.md#ci-验证与镜像发布)。
两者都附带 commit SHA tag、
`linux/amd64` 平台和 Buildx GHA cache。这个 tag 标识构建所用的源码提交，不是可按提交重现的
镜像摘要：基础镜像按 tag 解析，运行阶段执行 `apt-get upgrade`，因此同一次提交在不同日期构建
可能得到不同镜像。Docker Hub 凭据只来自 Actions secrets，不作为 build arg 或 image layer。

发布 Daemon 前，先在 Actions 确认目标提交的 `main` push 对应的 `docker-publish` 已整体成功：那次 run 已构建五平台归档并在各平台原生烟测，`build and push image` job 也已成功；手动验收、`dev` 构建或其他提交的成功记录不能替代。需要提前确认时，可在 `main` 上手动运行 [daemon-release](../../.github/workflows/daemon-release.yml) 并输入待发布的 tag，它执行与正式发布相同的核对但不发布。然后在该提交推送与仓库版本一致的 `v<version>` tag。daemon-release 按 tag 提交查验该记录，检查 tag 位于 `main` 历史、版本对齐及完整 Git 历史，从那次 run 下载归档并核对 SHA256 与元数据中的 tag、提交后创建 GitHub Release，不重新构建。归档 artifact 保留 30 天；超过后打 tag 需先重新运行该提交的 `main` run。最后确认 Release 附有五平台归档与校验文件。

外部 Compose 和 Gateway 配置只引用环境变量名。真实 database、S3、Provider、Gateway、registration credential 不进入本仓库、Docker build context、image layer、日志或报告。Daemon 的注册 token 保存在当前用户私有卡片目录中，不写入命令行或环境变量。本机 preview 的配置文件同样留在仓库之外、只有 owner 可读，脚本只把它当作数据面输入，不打印其中的值。共享数据库维护流程（产品导出配置、重建空库、当前 Schema 初始化与产品导入）见
[开发与测试](development-and-testing.md#共享数据库重建)。

---

上级：[系统设计](../system-design.md)。相关文档：[开发与测试](development-and-testing.md)、
[Environment Daemon 安装与运行](environment-daemon.md)、
[本地一键启动栈](../../deploy/local/README.md)、[Canvas/Storage 隔离测试栈](../../deploy/test/README.md)。
