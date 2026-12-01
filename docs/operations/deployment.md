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
移除 dependency 并重新构建后，该 Plugin 的管理端口、调度任务和模型工具都不存在。
顶层 `plugins` aggregator 只定义可构建模块，不决定发行物包含哪些 Plugin。
共享数据库且启用 Worker 的 App 节点必须运行同一 Fat JAR 和 Plugin 集合；改变 Plugin
依赖时先停止旧 Worker 领取新 Work、排空在途调用，再整体切换，不能让不同 Tool catalog
长期混跑。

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
配置同步只恢复配置，不恢复会话、空间、画布或运行历史；上传渠道技能包也需另行备份。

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
3. 部署 App 并指向新库，通过产品导入校验写入配置 YAML，核对导入预检报错与跳过项处置、
   Provider 凭据、Environment 注册令牌摘要与完整卡片配置（`note` 与 `daemonConfig`）。会话、空间、画布、运行历史与 Blob 引用保留在原库和备份中。
4. 启动已安装的 Daemon 并验收重连；需要安装时通过 Environment 安装弹窗生成命令并在主机执行。
   运行中协议版本不一致时，准入端点返回 HTTP 426 + protobuf `UpgradeRequired`，Daemon 据此执行本机受管更新；
   无法受管更新时需重新覆盖安装。
5. 验收健康、关键业务操作、Environment `READY` 与 Daemon 重连后再切换入口；原库、备份与镜像
   按保留策略冻结，便于回退。

共享 Workspace 只支持用当前 V1 初始化独立空库，不兼容旧数据面。切换获批后，停写并排空旧 App、Worker 和 Daemon，验证匹配的数据库与 S3 备份，再初始化空库。不混跑新旧应用、不改旧 Flyway 校验和、不从旧数据回填成员；原库与备份继续持有旧业务历史。隔离新库的对象写入和清理范围，确保新环境不能清扫旧对象。由管理员创建空间并显式分配成员，验收管理、成员协作和非成员拒绝后才开放流量。失败时保持停写，按下节成套恢复。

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
再批准停机和实际执行。初始化当前 Schema 后通过产品导入 YAML，恢复八类配置及文件随带的 Provider 凭据与注册令牌摘要。
会话、空间、画布、运行历史与 Blob 引用保留在冻结库/备份中，新的入口无法直接访问它们。
Environment 注册令牌摘要可恢复，已安装的 Daemon 用原令牌重连；重连仍须验收，Plugin 认证和部署级配置需另行准备（如 OpenCLI 的独立 Plugin 普通配置与 `apiKey` 静态秘密，由独立 Plugin 管理）。结构调整仅允许通过配置导出备份后由数据所有者授权重建，严禁在已有部署或共享数据库上就地执行未授权改动。
reset 不删除 S3 对象；这些对象仍受备份恢复策略保护，不能凭新库无引用就清理。

验收完成且确认备份可恢复后，可用 `reset-database.sh --cleanup-snapshots --dry-run`
预览，再用 `--cleanup-snapshots` 确认删除目标库的全部冻结快照。默认重建不自动清理；
清理包括最新快照，删除后无法直接切回重建前的数据库。连接与范围见[清理冻结快照](development-and-testing.md#清理冻结快照)。

## 生产部署与反向代理

Studio 的登录与资源授权由应用处理。向局域网或公网暴露前，必须在外部入口配置 TLS 和访问控制；
容器本身保持 `127.0.0.1` 或内部网络绑定，由反向代理承担对外职责。浏览器登录、退出、非 GET/HEAD Studio API 与浏览器 WebSocket 握手必须携带唯一且有效的 `Origin`，scheme、host 和有效端口必须与 Studio 的浏览器入口完全一致。代理应原样传递 `Origin`，移除客户端提供的 `Forwarded` 和 `X-Forwarded-*`，再设置反映外部地址的 `X-Forwarded-Proto`、`X-Forwarded-Host` 和 `X-Forwarded-Port`。

反向代理需要覆盖以下流量：

| 流量 | 端点 | 要求 |
| --- | --- | --- |
| UI 与 REST API | 全部路径，含 SPA 深层路径 | 透传到 App `8080`；App 自行返回 `index.html` fallback |
| Environment Daemon gateway | `/ws/daemon` | 透传 WebSocket；承载 Daemon 准入、控制流与环境隧道数据面 |
| 浏览器 Application Event WebSocket | `/ws/events` | 透传 WebSocket；断线后客户端靠 REST snapshot 重新同步，并以新连接身份登记 IDE 使用证明 |
| 同源 IDE 数据面与固定入口 | `/ide/{environmentId}/{viewId}/` | 透传 HTTP 与 WebSocket upgrade；保持 view route base 与 Host/Origin 转发 |

按路径单独放行 WebSocket 的代理只需放行 `/ws/` 与 `/ide/`；其余 `/api/`、`/actuator/`
与 SPA 深层路径都走普通 HTTP。

`prod` profile 启用 `server.forward-headers-strategy=framework`，因此代理必须正确设置
`X-Forwarded-Proto`/`X-Forwarded-Host`，否则重定向与 cookies 会指向内部地址。

预签名 URL 与 WebSocket 是部署时最容易出错的两处：前者要求浏览器可访问实际预签名地址（若配置了
`KK_STUDIO_STORAGE_S3_PUBLIC_ENDPOINT` 则使用该 origin，缺省时回退到 `KK_STUDIO_STORAGE_S3_ENDPOINT`）；后者要求终止浏览器侧 WebSocket
（`/ws/events` 与 IDE 视图）的代理层启用 `permessage-deflate` 压缩扩展，而 Daemon 与 Studio 之间的
WSS 传输不协商压缩扩展（见 [Environment Daemon 安装与运行](environment-daemon.md)）。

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

`kk-studio-distributed` project 是免费 mock 拓扑：App 镜像复用
[deploy/local/Dockerfile](../../deploy/local/Dockerfile)，Daemon 镜像复用
[deploy/reliability/daemon.Dockerfile](../../deploy/reliability/daemon.Dockerfile)，HTTP mock 直接
挂载 [`deploy/test/mock`](../../deploy/test/mock)。

```bash
./scripts/dev/verify/e2e/distributed.sh up [--skip-build]
./scripts/dev/verify/e2e/distributed.sh status
./scripts/dev/verify/e2e/distributed.sh verify       # 静态拓扑校验，不启动容器
./scripts/dev/verify/e2e/distributed.sh down --volumes
```

`node-a-db`、`node-b-db`、`daemon-a`、`daemon-b`、`daemon-c` 都是 `internal: true`，没有任何网络同时包含
App-A 与 App-B；宿主只经 `app-ingress-a`/`app-ingress-b` 发布 loopback 端口（默认 app-a
`18082`、app-b `18083`，PostgreSQL `15433`、MinIO `19001`、mock `18090`）。受控中转服务
`daemon-ingress` 同时接入 `daemon-a`、`daemon-b` 与 `daemon-c`，只接受经 DNS 校验源地址来自
`daemon-c` 的 L4 TCP 连接，并按 `app-a` -> `app-b` 顺序故障重试，不连通两个 App。两个 App 共享同一
PostgreSQL database 与 MinIO bucket，节点身份用可覆盖的 disposable 变量表达：

```text
DISTRIBUTED_ENV_A_NAME=distributed-a
DISTRIBUTED_ENV_B_NAME=distributed-b
DISTRIBUTED_ENV_C_NAME=distributed-c
DISTRIBUTED_DAEMON_A_REGISTRATION_TOKEN=e2e-token-dist-a
DISTRIBUTED_DAEMON_B_REGISTRATION_TOKEN=e2e-token-dist-b
DISTRIBUTED_DAEMON_C_REGISTRATION_TOKEN=e2e-token-dist-c
DISTRIBUTED_APP_A_PORT=18082
DISTRIBUTED_APP_B_PORT=18083
```

两节点配置 `KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT=10s`、`KK_STUDIO_HARNESS_DISPATCHER_LEASE_DURATION=10s`、
`SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=100s` 与 `stop_grace_period: 120s`，支持在优雅停止时主动排空在途工具并释放路由租约。
distributed.sh 提供受控命令集：`disconnect-db-a` / `reconnect-db-a` 注入 DB 网络断开；
`stop-app-a` / `stop-app-b`、`start-app-a` / `start-app-b`、`kill-app-a` / `kill-app-b` 与
`restart-daemon-c` 编排滚动发布排空与故障接管。
[`scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh) 的 `--distributed` 通过该入口启停栈
并在退出时清理。

### [`deploy/reliability`](../../deploy/reliability)：App + Environment Daemon

`kk-studio-reliability` project 运行 `e2e` profile 的 App 与容器内 Daemon，用于 Environment
工具隔离、S3 和显式可靠性矩阵。`reliability` network 是 `internal: true`，App 另加入
`app-ingress` 发布 loopback API（默认 `RELIABILITY_APP_PORT=18091`，MinIO
`RELIABILITY_MINIO_PORT=19002`）。

```bash
./scripts/dev/verify/reliability/stack.sh up
./scripts/dev/verify/reliability/stack.sh status
./scripts/dev/verify/reliability/stack.sh inspect
./scripts/dev/verify/reliability/stack.sh logs postgres app workspace-init daemon
./scripts/dev/verify/reliability/stack.sh down --volumes
```

Daemon 不发布宿主端口，只经 `ws://app:8080/ws/daemon` 连接 App。

每个容器只承载一张卡片。容器入口先物化本地配置缓存与凭证：由发行归档内的冻结 Node
调用 `daemon-config-cache.mjs`，按 `KK_STUDIO_DAEMON_ENVIRONMENT_ID`（或
`KK_STUDIO_DAEMON_ENVIRONMENT_NAME`）从 Studio 读取卡片。容器只用于一次性测试栈：
通过 `e2e` profile 预置的管理员账号登录，再用返回的会话和 Studio 精确 Origin 调用卡片 API。
会话仅留在引导进程中，不写入文件、不传给 Daemon。必要时把 `studioUrl` 修正为
`http://app:8080`，写出 `{environmentId, version, daemonConfig}` 形式的
`/workspace/.kk-studio/daemon.json`；注册凭证单独写入同目录的 `daemon.token`
（目录 0700、文件 0600），随后直接启动 Daemon，并只传入
`--config /workspace/.kk-studio/daemon.json`。凭证文本既不进入 argv（`ps` 不可见），也不残留在
`/proc/<pid>/environ`；Daemon 从配置的 `studioUrl` 派生 gateway。数据目录取配置文件的父目录。
相关入口环境变量为 `KK_STUDIO_DAEMON_STUDIO_URL`、`KK_STUDIO_DAEMON_ENVIRONMENT_ID` / `_NAME`、
`KK_STUDIO_DAEMON_REGISTRATION_TOKEN`、可选的 `KK_STUDIO_DAEMON_ROOT` 与
`KK_STUDIO_DAEMON_DIST`。

[daemon.Dockerfile](../../deploy/reliability/daemon.Dockerfile) 使用 Go 1.27.4 构建静态 Daemon，
并用与发布相同的 [`prepare-release.sh`](../../scripts/daemon/prepare-release.sh) 在本地打包：校验固定的上游
code-server 后应用受管启动与工作台 overlay，再暂存最终归档；这一步不上传发行资产。Node 24.21.0 builder
负责归档与 npm CLI 依赖准备。运行镜像基于 `debian:bookworm-slim`，安装 bash、
ca-certificates、git、libstdc++，**不安装系统 Node 或 JRE**。唯一的 Node 二进制来自归档内冻结的
code-server 运行时（`runtime/code-server/lib/node`，链接为 `/usr/local/bin/node`）；`npm`/`npx`
包装脚本也使用该运行时。Daemon 位于 `/opt/kk-studio/daemon/kk-studio-daemon`，归档运行时和 IDE
扩展与二进制并列，容器用户为 uid/gid `10001`。Daemon 只挂载一个 `/workspace` named volume，
`workspace-init` 完成 owner 初始化（`chown 10001:10001`）后才启动。

`up` 等待 PostgreSQL health、App `/actuator/health` 和公共 `GET /api/platform/environments` 的
`status=READY`。`inspect` fail closed 检查：

- Daemon uid 不是 root（10001）；
- mount 只有 `volume -> /workspace` 且可写、没有 bind mount，且恰好只有一个挂载卷；
- Daemon 可执行，code-server Node 是归档内的冻结运行时，`rg`/`fd` 不存在，且**不含任何 JRE**；
- workspace 可写、Environment `READY`；
- Compose config 不含 provider credential 或 bind mount。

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
| reliability | stack identity | `RELIABILITY_APP_PORT`、`RELIABILITY_MINIO_PORT`、`RELIABILITY_ENV_NAME`、`RELIABILITY_REGISTRATION_TOKEN` |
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
- Plugin 凭据、Provider 密钥与 Skill 仓库令牌以明文保存在数据库中，其保护依赖数据库本身的访问控制与备份加密；
  它们绝不出现在 API 响应、日志或模型上下文中。配置同步导出会携带 Provider 凭据与 Skill 仓库令牌原值、
  Environment registration token 摘要（hash）（Plugin 秘密不导出），导出文件必须按秘密保管。
- Plugin 资源端口只在需要时接受外部内容：会话资源下载以调用方的 Harness Thread 归属授权，
  远端媒体暂存只允许公网 HTTPS 目标（私网/保留/环回等地址一律拒绝，因此节点必须能对目标
  主机做正向解析）、受默认 `256MiB` 与 `1GiB` 硬上限的字节预算约束，并在成功后立即删除
  临时文件。放宽 `KK_STUDIO_PLUGINS_RESOURCE_MAX_BYTES`、把目标指向内网或让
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

Backend 的运行代理在 **系统设置 → 网络**（`backendNetwork`）保存，只配置一个无认证 HTTP 代理地址
`http://host:port`；HTTPS 请求通过 CONNECT。地址留空即强制直连，不继承宿主环境变量。
保存后新发起的 Backend HTTP 请求使用新代理，无需重启；在途请求和响应流继续完成，
无模型、Git 或插件单独覆盖。绕过规则用逗号分隔，
支持主机、域名后缀、IP、可选端口、`*` 与 IPv4/IPv6 CIDR，例如
`localhost,127.*,::1,192.168.0.0/16,minio,*.internal`；CIDR 只按目标 URL 中的数值 IP 逐位匹配，
不为域名解析 DNS，按域名访问的内网服务仍应写域名规则。不支持 SOCKS、代理认证或 TLS 到代理。
代理失败不会自动改为直连。
本机/内网 S3、Hub、ComfyUI 应纳入绕过规则；多节点代理地址必须对每个节点可达，
容器里的 `127.0.0.1` 不是宿主机。公网媒体下载即使走代理也要求 Backend 正向解析
并校验全部地址，CONNECT 固定到已校验 IP，不能用代理绕过公网地址准入。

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
ss -ltnp | grep -E ':8080|:5432|:9000|:15432|:15433|:18082|:18083|:18088|:18089|:18090|:19000|:19001|:19002|:18091' || true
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
2. 代理终结 TLS：每个节点的代理在本机终结 TLS，再通过专用本地链路转发到该节点的 App；不要让解密后的流量跨节点或暴露 App 的明文端口。`internal-url` 指向代理的 HTTPS origin。代理需要支持 WebSocket Upgrade，并保留内部请求的方法、路径、查询和认证头。

发起方向（本节点调用其他节点）的信任由 `kk-studio.cluster.ssl-bundle` 决定：设置时节点间 HTTP 客户端与 IDE
WebSocket 转发共用该 bundle 的 SSLContext（通常是包含集群 CA 的信任材料，PEM 形式为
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

Environment Daemon 不属于服务端 App 容器：需要主机能力时，先在 Studio 保存该卡片的
`daemonConfig`，再到目标主机通过安装弹窗选择 OS、复制命令并执行；宿主 Daemon 按配置中的
studioUrl 连接服务端 App 的 `wss://<studio-origin>/ws/daemon`。安装机制、卡片配置字段、注册
token 文件、更新与卸载见 [Environment Daemon 安装与运行](environment-daemon.md)。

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

外部 Compose 和 Gateway 配置只引用环境变量名。真实 database、S3、Provider、Gateway、
registration credential 不进入本仓库、Docker build context、image layer、日志
或报告；registration token 只经 owner-only 的 `daemon.token` 兄弟文件传递，由 `install` 的
`--config-file` / `--token-file` 读取，不出现在 Daemon argv 或环境变量中。本机 preview 的配置文件同样
留在仓库之外、只有 owner 可读，脚本
只把它当作数据面输入，不打印其中的值。共享数据库维护流程（产品导出配置、重建空库、当前 Schema 初始化与产品导入）见
[开发与测试](development-and-testing.md#共享数据库重建)。

---

上级：[系统设计](../system-design.md)。相关文档：[开发与测试](development-and-testing.md)、
[Environment Daemon 安装与运行](environment-daemon.md)、
[本地一键启动栈](../../deploy/local/README.md)、[Canvas/Storage 隔离测试栈](../../deploy/test/README.md)。
