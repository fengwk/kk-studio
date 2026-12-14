# 开发与测试

本文面向修改本仓库的开发者：准备工作站、跑日常开发循环、按意图选择质量检查，并说明 E2E、
可靠性、性能、供应链和共享数据面联调的操作方式。Fat JAR、Compose 栈和生产拓扑见
[部署与运行](deployment.md)；跨模块边界和全局不变量见[系统设计](../system-design.md)。

## 前置条件

| 工具 | 用途与约束 |
| --- | --- |
| JDK 21 | 所有 Maven 命令显式使用 `JAVA_HOME_21`；根 POM 的 `maven.compiler.release` 是 `21`。可靠性与分布式栈的 TLS truststore 使用 `JAVA_HOME`，运行前设为本机 JDK 21（例如 `/usr/local/opt/jdk21`） |
| Maven | 通过 `mvn` 可用；[`scripts/dev/app.sh`](../../scripts/dev/app.sh)、[`scripts/dev/verify/e2e/lib.sh`](../../scripts/dev/verify/e2e/lib.sh)、[`scripts/dev/verify/supply-chain/run.sh`](../../scripts/dev/verify/supply-chain/run.sh) 优先取 `JAVA_HOME_21`，否则取 `JAVA_HOME`，检查 java 可执行但不检查版本号，调用方须确保为 21；[`regression.sh`](../../scripts/dev/verify/reliability/regression.sh) 只接受 `JAVA_HOME_21` 并校验版本 |
| Node 与 npm | Frontend 依赖由 [`package-lock.json`](../../frontend/package-lock.json) 固定；`distribution` profile 会自动安装 Node `v24.21.0` 与 npm `11.9.0`；运行可靠性/分布式栈前执行 `npm --prefix frontend ci`，安装 browser relay bundle 所需的链接包 |
| Docker 与 Compose v2 | 本地栈、测试栈、性能基线和镜像扫描需要 |
| 媒体工具 | 宿主运行媒体探针与上传测试时，PATH 需包含 `ffprobe` 和下方编译的 `kk-studio-heif-probe` |
| `curl`、`jq`、`lsof` | [scripts/dev/app.sh](../../scripts/dev/app.sh) 的启动硬依赖；端口与健康探测使用 lsof/curl |

**JDK 21 虚拟线程。** Daemon 连接、Mux 和 WebSocket 路径上可能由虚拟线程执行的阻塞等待使用 `ReentrantLock` 与 `Condition`。在内置监视器内阻塞会占住载体线程；全部载体线程被占满时，JDBC 和 I/O 完成后等待结果的虚拟线程也无法继续运行。[web 模块的 Surefire](../../web/pom.xml) 用 `-Djdk.virtualThreadScheduler.parallelism=2` 模拟双核主机，测试必须在此设置下通过。

在 Ubuntu 宿主安装 `ffmpeg`、`gcc`、`libc6-dev`、`libheif-dev`、`zlib1g-dev` 和 `pkg-config` 后，从仓库根目录编译探针：

```bash
probe_bin="$(mktemp -d)"
heif_flags="$(pkg-config --cflags --libs libheif)" &&
  cc -O2 -Wall -Wextra -Werror deploy/local/media/kk-studio-heif-probe.c \
    $heif_flags -o "$probe_bin/kk-studio-heif-probe" &&
  export PATH="$probe_bin:$PATH"
```

数据库与服务由容器提供：[deploy/local](../../deploy/local/README.md) 覆盖主要本地路径，
[deploy/test](../../deploy/test/README.md) 提供隔离离线栈。开发循环默认连接 PostgreSQL，
因此先准备可丢弃的数据库与 S3。不要不加区分地把两个栈都启动：
本地栈默认数据库是 `kk_studio`，test 栈是 `canvas_test`，而宿主 `e2e` profile 默认连接
`127.0.0.1:5432/kk_studio_e2e`；还需按 profile/环境配置实际连接项，启动依赖不等于已经创建所需数据库。

## 日常开发循环

[scripts/dev/app.sh](../../scripts/dev/app.sh) 是 Backend 与 Vite 的统一入口：

```bash
./scripts/dev/app.sh start
./scripts/dev/app.sh status
./scripts/dev/app.sh logs all
./scripts/dev/app.sh stop
```

`start` 先执行 stop 流程、检查端口占用、按需用 Maven 打包 Backend、按需安装前端依赖，等
Backend API ready 后再启动 Vite；`restart` 等价于 `stop` 后再 `start`；`logs` 与 `tail` 接受可选
目标 `backend`、`frontend`、`all`。Backend 产物是 `web/target/kk-studio-web-<version>.jar`（`<version>`
取根 POM 的 `<version>`，脚本不写死），
log 与 PID 文件都在 `DEV_WORK_DIR` 下。

可用环境变量：

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `BACKEND_HOST` / `BACKEND_PORT` | `127.0.0.1` / `18080` | Backend 监听地址与端口 |
| `FRONTEND_HOST` / `FRONTEND_PORT` | `127.0.0.1` / `5173` | Vite 监听地址与端口 |
| `SPRING_PROFILES_ACTIVE` | `e2e` | Backend profile |
| `DEV_WORK_DIR` | `runtime/dev` | log 与 PID 目录 |
| `DEV_KILL_PORTS` | `true` | stop 流程终止 dev 端口的任意监听者，start/restart 也调用它；false 只停止 PID 文件管理的进程 |
| `DEV_SKIP_PACKAGE` | `false` | JAR 与 `web/target/.kk-studio-revision` 记录的修订都匹配当前 `HEAD` 时跳过 Maven |
| `DEV_SKIP_NPM_INSTALL` | `false` | 完全跳过前端依赖安装或刷新 |
| `DEV_READY_TIMEOUT_SECONDS` | `90` | 等待 Backend/Vite ready 的预算，超时打印日志并以非零状态退出 |
| `LOG_LINES` | `120` | `logs` 与 `tail` 打印的最近行数 |
| `JAVA_OPTS` | 空 | 传给 Backend JVM |
| `SHARED_PREVIEW_ENV_FILE` | 未设置 | 显式给出时按字面量读取外部数据面配置；见[本机 preview 的外部数据面](#本机-preview-的外部数据面) |

`DEV_KILL_PORTS=true` 会温和终止端口上的任意监听进程，仍存活则强杀，运行前确认端口归属；
不允许清理其他进程时设为 `false`，端口冲突将由启动检查报错。PID 文件只属于当前受管实例，
不要复用其他工作区的运行目录。

`e2e` profile 启用时，宿主同步器会按需读取 Google、OpenAI Responses、MiniMax Anthropic 和
DeepSeek 四组完整 credential pair，经 backend API 写入 E2E database 中对应的 seed Provider
row。Backend、Vite 和 Daemon 长驻进程都显式移除 `TEST_*` 变量，这些变量只向短生命周期的同步器
透传；credential 不进入 seed SQL/resource，密钥与 endpoint 不打印。

要让本机 Backend 连接远端部署已有的 PostgreSQL/S3，用 [scripts/dev/shared-preview.sh](../../scripts/dev/shared-preview.sh)
代替 `scripts/dev/app.sh`：它固定 `prod` profile、关闭 Flyway 与 Harness worker，并从一份 owner-only
配置文件读取数据面 endpoint 与凭据；完整契约与配置键见下文
[本机 preview 的外部数据面](#本机-preview-的外部数据面)。

Vite 默认只监听 `127.0.0.1` 并使用自带 Host allowlist。需要容器或远程开发时由调用方用
`--host` 显式覆盖，仓库默认不向全部网卡开放。

## 按意图选择检查

| 意图 | 命令 |
| --- | --- |
| 只做 Java 静态与格式检查 | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp validate` |
| 编译 main/test 源码，不执行测试 | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp test-compile` |
| 跑 Java 单元与集成测试 | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp test` |
| 触发关键类覆盖率门禁 | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp verify` |
| 空库启动与基线不一致数据库的拒绝验收（classpath 模式） | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am test -Dtest=WebApplicationStartupSubprocessTest -Dsurefire.failIfNoSpecifiedTests=false` |
| 当前启动验收（Fat JAR 产物模式） | 同上追加 `'-Dkkstudio.startup.test.jar=<absolute web/target/kk-studio-web-<version>.jar>'`；两种模式都要求全部用例真实通过 |
| Studio 与 Daemon 的 Mux IDE 跨语言测试 | 从仓库根目录使用 JDK 21 编译 Go transport 测试 peer，并执行 Java 测试：`peer_dir=$(mktemp -d); trap 'rm -rf "$peer_dir"' EXIT; (cd daemon && CGO_ENABLED=0 go test -c ./internal/transport -o "$peer_dir/peer"); IDE_MUX_TEST_PEER="$peer_dir/peer" env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl platform/daemon-server -am test -Dtest=GoldenTest,SessionTest,SessionRevisionTest,SessionWireTest,ControlProtocolCodecTest,MuxIdeCrossLanguageTest -Dsurefire.failIfNoSpecifiedTests=false`。该测试覆盖真实 Java ↔ Go Noise Mux、IDE 数据交换，以及 Go 对 Java 发出的流授权和连接授权更新、撤销及 ACK 的处理；不覆盖生产注册准入。 |
| Execution Control Java ↔ Go（默认跳过） | 从仓库根目录将 `go test -c ./cmd/kk-cli` 的产物绝对路径设为 `KK_EXECUTION_TEST_PEER`，另将 `go build ./cmd/kk-cli` 构建的 CLI 可执行文件绝对路径设为 `KK_EXECUTION_TEST_CLI`（两条 Go 命令都在 `daemon/` 下执行，分别用 `-o` 指定输出）。两个变量都设置后执行 `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl platform/daemon-server -am test -Dtest=ExecutionControlInteropTest -Dsurefire.failIfNoSpecifiedTests=false`。 |
| Local Turn Mux Java ↔ Go（假 CLI，默认跳过） | 设置 `LOCAL_TURN_TEST_PEER` 为在 `daemon/` 用 `go test -c ./internal/transport` 构建的 peer 的绝对路径，设置 `KK_LOCALAGENT_TEST_NODE` 为 Node 24 可执行文件的绝对路径。在 `daemon/localagent-bridge` 中用 Node 24 执行 `npm ci && npm run build`，再设置 `LOCAL_TURN_TEST_BRIDGE_DIR` 为该目录的绝对路径（包含构建后的 `dist/bridge.mjs`）。运行 `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl platform/daemon-server -am test -Dtest=MuxAgentTurnCrossLanguageTest -Dsurefire.failIfNoSpecifiedTests=false`。 |
| Web → Local Worker → PostgreSQL → Go Daemon（A1 假 CLI，默认跳过） | 设置 `KK_LOCALAGENT_PRODUCTION_TEST=1` 和 `KK_LOCALAGENT_TEST_NODE=<absolute-Node-24-binary>`，在 `daemon/localagent-bridge` 以 Node 24 执行 `npm ci && npm run build` 后运行 `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am test -Dtest=LocalTurnProductionChainTest -Dsurefire.failIfNoSpecifiedTests=false`。测试使用 Docker PostgreSQL，覆盖 HTTP/WS Local 能力、Claude steer 和 OpenCode 无 steer 时的下一回合排队、原生待办和答复、恢复与回落、原生压缩后同会话续作及拒绝路径、换 Actor、跨 Driver 历史与委派、Stop 和独立退出确认。假 CLI 在 Local 回合内调用真实 `kk-cli`，验证空间与会话读取、Environment 枚举、跨第二台 Daemon 的 `env exec` / `env cp`、插件枚举和旧句柄拒绝；不启动厂商 CLI 或调用模型。 |
| Daemon IDE 协议与视图生命周期 | `cd daemon && CGO_ENABLED=0 go test ./internal/protocol ./internal/ide`；扩展宿主测试运行 `node --test daemon/ide-extension/extension.test.cjs` |
| Studio → Daemon → code-server 真实链路（需 Docker、受管 code-server 发行目录；默认跳过） | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am test -Dtest=IdeProductionChainAcceptanceTest -Dsurefire.failIfNoSpecifiedTests=false -Dkk-studio.it.ide.node=<absolute-Node-24-binary> -Dkk-studio.it.ide.code-server-release=<absolute-release-dir>`；追加 `-Dkk-studio.it.ide.playwright-module=<absolute-Playwright-module>` 运行真实 Chromium，再追加 `-Dkk-studio.it.ide.records-dir=<private-records-dir>` 保留日志；未设置发行目录时整组跳过 |
| IDE 后端快照与服务定向测试 | `env JAVA_HOME="$JAVA_HOME_21" mvn -pl apps/ide -am test -Dtest=IdeViewSnapshotStoreTest,IdeViewServiceTest` |
| 只格式化本次改动的 Java 文件 | `env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl <module> spotless:apply '-DspotlessFiles=<file-regex>'` |
| 前端单元测试 / lint / 类型与构建 / 覆盖率 | `npm --prefix frontend run test`、`run lint`、`run typecheck`、`run typecheck:test`、`run build`、`run coverage` |
| Daemon 单元测试与覆盖率 | `cd daemon && CGO_ENABLED=0 go test ./...`；行覆盖率可用 `go test -cover ./...`；IDE 扩展运行 `node --test daemon/ide-extension/extension.test.cjs`
| Daemon 发行归档打包与验收 | `bash scripts/daemon/prepare-release.sh v<version> <os> <arch>`，再 `bash scripts/daemon/smoke-archive.sh <archive>`；归档只在同宿主平台上通过验收 |
| 校验 Compose 配置 | `docker compose -f deploy/local/compose.yaml config --quiet` 等，见下文 |
| 隔离栈 smoke | `./scripts/dev/verify/smoke/offline-workspace.sh`；`--with-app` 增加应用契约，见 [deploy/test](../../deploy/test/README.md) |
| 免费 API 契约矩阵 | [`./scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh) |
| 查 API case 与执行条件 | `./scripts/dev/verify/e2e/run.sh --list`、`./scripts/dev/verify/e2e/run.sh --docs`；UI case 见 [E2E](#e2e) |
| 文档与敏感数据门禁 | `node scripts/dev/verify/repository/check.mjs`、`node scripts/dev/verify/repository/check-sensitive-data.mjs` |
| 传输契约与能力 manifest 校验 | [`scripts/dev/verify/generated-contracts/check.sh`](../../scripts/dev/verify/generated-contracts/check.sh) |
| 可靠性确定性回归 | `./scripts/dev/verify/reliability/regression.sh --iterations 1` |
| 离线性能基线 | `./scripts/dev/verify/performance/run.sh` |
| 供应链 SBOM / 漏洞门禁 | `./scripts/dev/verify/supply-chain/run.sh all` |

真实 Provider、真实 Tool、UI、分布式和镜像扫描都只在显式开关下运行，默认路径不产生模型费用。

### IDE 静态资源与能力契约

受管工作台核心静态资源由 `stage:ide-static` 根据 `daemon/runtime-manifest.json` 中的 code-server 版本与五个平台归档 SHA-256 校验后暂存；五个平台的核心浏览器资源还必须逐文件一致。Web distribution 打包会自动执行 staging：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am -Pdistribution -DskipTests package
```

只需单独暂存时，可用 Node 运行同一脚本；第二个参数可选，提供含五个平台归档的目录可离线 staging，否则从清单中的官方 URL 下载：

```bash
stage_dir="$(mktemp -d)"
npm --prefix frontend run stage:ide-static -- "$stage_dir/ide-static"
# 离线时追加包含五个平台归档的目录：
npm --prefix frontend run stage:ide-static -- "$stage_dir/ide-static" "$CODE_SERVER_ARCHIVE_DIR"
```

Capability JSON Schema 的唯一源是 Java classpath 资源；[`platform/daemon-server/src/main/protocol/capability-versions.json`](../../platform/daemon-server/src/main/protocol/capability-versions.json) 保存各 capability 的整数版本和源文件 SHA-256 digest，Go manifest 与 schema 副本是生成物。修改某项能力的协议/schema 时，先在该 manifest 中递增受影响 capability 的版本，再运行写入流程；它重算 digest 并更新副本及相关生成协议。共享宿主协议变化时，递增所有引用该源文件的 capability。提交前检查：

```bash
scripts/dev/verify/generated-contracts/write.sh   # 仅在源契约变更并已 bump 版本时运行
scripts/dev/verify/generated-contracts/check.sh   # 只读校验生成物、digest 与 HTTP 契约
```

`check.sh` 默认以 HEAD 为版本基线；集成时可用 `CAPABILITY_VERSION_BASE_REF=<ref>` 指定比较基线。完整来源、映射与生成边界见[传输契约生成](../../scripts/dev/verify/generated-contracts/README.md)。

日常改动先做静态检查与受影响模块的编译/定向测试，再按风险选择更接近真实环境的验证。
免费只表示不调用付费模型，不表示无副作用：E2E 会写测试数据，离线 smoke/性能入口会建镜像、
启停容器并删除同名测试栈卷；供应链除离线 `test` 子命令外还可能下载依赖、漏洞库或镜像。
Canvas E2E 创建的画布不会通过 HTTP 删除，应使用可丢弃的测试数据环境。

### 真实 IDE 与 Daemon 验收

真实链路不使用 mock `/views`，也不依靠假时钟等待占用窗口。协议与 Daemon IDE 生命周期回归运行 `cd daemon && go test ./internal/protocol ./internal/ide`，扩展宿主行为运行 `node --test daemon/ide-extension/extension.test.cjs`；
受管 code-server 的真实入口由下方 `IdeProductionChainAcceptanceTest` 验证，缺少发行目录时整组跳过，不能记作已通过。

Studio → Daemon → code-server 的真实链路入口是
[`IdeProductionChainAcceptanceTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java)，
命令见上表。测试在临时目录构建 Go 1.27.4 Daemon；真实 Chromium 驱动另需显式 Node 24 的
`-Dkk-studio.it.ide.node`、`-Dkk-studio.it.ide.playwright-module` 与受管 code-server 的
`-Dkk-studio.it.ide.code-server-release`。该目录是 Daemon 发行包里的 `runtime/code-server`，包含正式主题。也可按运行时清单校验宿主平台的 code-server 归档 SHA-256，解包到独立临时目录，运行 `python3 -B scripts/dev/preview/vscode-theme/build_managed.py --staged-runtime <解包后的发行目录>`，再把该目录传给测试。已随 Daemon 打包的目录无需重复暂存。用 `-Dkk-studio.it.ide.records-dir` 指定私有记录目录。
该入口使用真实控制连接、Web 数据面和浏览器页面，不拦截 `/views`，并以服务端权威快照验证绑定。浏览器 reload、旧 WS 重叠、复制 tab 与 BFCache 等场景必须使用同一真实浏览器入口验证；只有实际完成并报告的场景才算覆盖，不预设或编造用例数。显式给出无效 Node、发行目录或 Playwright 路径必须使测试失败，不能降级为 skipped 或本地 stub。

验证同一绑定内普通刷新后的活动编辑器时，使用包含刷新修复的 code-server 构建，按上述命令用 `-Dtest=IdeProductionChainAcceptanceTest#restoresActiveEditorAcrossBrowserReloadsThroughGateway` 定向运行。Chromium 通过 Studio 网关交替激活两个文件，立即刷新，共 20 次；每次确认续用原视图并恢复刷新前的活动编辑器。

验证受管视图到期后的本机草稿恢复时，按上述真实链路命令追加 `-Dkk-studio.it.ide.lease-expiry=true`，并用 `-Dtest=IdeProductionChainAcceptanceTest#preservesDirtyTextForLocalRecoveryWhenLeaseReclaimsView` 定向运行。该用例使用 Daemon 的真实 10 分钟租约：保留有未保存文本的 Chromium 工作台，撤回使用证明，检查到期回收留下完整的本机草稿、宿主原文件不变，且旧入口与原视图的重新绑定请求均被拒绝。

`-Dkk-studio.it.ide.studio-ui=true` 测量 Studio 界面的冷开、第二个新窗和原空间窗格恢复，需要真实 SPA。在隔离工作树的仓库根目录构建发行版并将 SPA 复制到测试类路径，避免测试用的 `index.html` 遮蔽发行版入口：

```sh
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am -Pdistribution -DskipTests package
cp -a web/target/classes/static/. web/target/test-classes/static/
```

按上述真实链路命令追加 `-Dkk-studio.it.ide.studio-ui=true`，用 `-Dtest=IdeProductionChainAcceptanceTest#observesStudioUiForColdOpenSecondWindowAndOriginalWindowResume` 定向运行。验收后清理复制的文件，再运行依赖测试资源的用例。

驱动通过真实界面打开两个 IDE 窗口，再切到共享同一 Environment 的另一 ChatSpace；原视图在 `IDE Windows` 中不提供 `Resume`。返回原 ChatSpace 后，两块窗格恢复原视图并获得新 epoch；此时从清单恢复已有窗格只聚焦，不另发 PUT。空间往返保持同一 Document 和 `/ws/client` 连接，usage revision 单调递增。

随后刷新 Studio 顶层页面。新 Document 与新的 `/ws/client` 恢复同一浏览器会话的两个原视图，各自获得更新的 epoch，并复用同一 code-server 进程。每次 PUT 都验证有对应的意图及阻塞 ACK；若刷新时先收到 `409 VIEW_IN_USE`，后续尝试必须换用新 claim 和 ACK。成功绑定须收到原生 T4；整个过程不发视图预读 `GET` 或关闭请求。`studio-ui-timing-*.json` 记录六次绑定的阶段毫秒数、epoch、连接／文档／读取计数与 PID，不记录浏览器凭据。T0 是界面开始开窗流程的时点；单次本机样本不作为性能门槛。

验证原生 `Open Folder` 时，驱动等初始目录列表加载完成，再输入带末尾分隔符的目标路径。输入值完全匹配、目标子目录已显示、加载完成且没有活动行后，只点击一次 OK，检查选择器关闭、原生 `open-folder` 消息和 Studio 的目录 PUT。若活动行是目录，VS Code 的确认语义是进入该目录，而不是提交路径。

同一用例默认使用 loopback。要在隔离测试中复验普通 LAN HTTP，额外传入 `-Dkk-studio.it.ide.studio-ui.lan-ipv4=<本机已分配的私网 IPv4>`。该选项只为此用例开启一个临时 Jetty HTTP connector，只接受本机该地址发起的连接；Chromium 只直连该测试地址和端口，Daemon 初次绑定仍走 `127.0.0.1`。不要指向 NAS、公网或已有 Studio 实例。用实际前端构建和本地受管 code-server staging；候选构建应记录其来源，不以目录里的版本号代替发布包身份。

LAN 模式要求 Chromium 报告 `window.isSecureContext === false` 且无 Web Locks，并在两个窗格间来回切换，确认不产生额外绑定或关闭。首个工作台导航单独记录 `Origin`、`Sec-Fetch-Site` 是否存在及 `Referer` 是否精确同源，只记录布尔值，不记录头内容。两种主要来源头都缺失时，普通 HTTP 工作台读取使用[同源网关的 Referer 校验](../modules/ide.md)。Service Worker 和 Webview 不属于这项核心验收，不开启浏览器安全例外，也不伪造请求头。

### CI 验证与镜像发布

`docker-publish` 每次触发都执行版本、文档、敏感数据与能力 Schema 同步检查。`main` push 的 preflight 还运行仓库脚本测试，
并与八个 Java 测试分片、发行包门禁、前端检查和两个浏览器分片、Daemon 五平台矩阵并行；preflight 通过后还构建 Daemon 发行归档并在五个平台烟测。
发布等待所有门禁通过；单次 `main` run 开始时最多同时运行 20 个 job。
目标为 `main` 或 `dev` 的普通 `pull_request` 不按路径过滤，同样运行 preflight、Java 测试分片和发行包门禁。
PR 会上传分片执行数据供覆盖率合并，但不会暂存或上传发布 artifact、使用镜像仓库凭据或发布镜像。
独立前端门禁和可复用 Daemon CI 不在这条 PR 路径上运行；Daemon 工作流自身的 PR 触发规则不变。

`dev` push 通过基础 preflight 后默认只以源码构建发布，
不会执行这些重门禁，因此不能把 dev 镜像构建成功当作测试通过。需要在合入 main 前运行完整 CI 时，
先把待验证提交推送到目标分支，再显式运行不发布模式：

```bash
gh workflow run docker-publish.yml --ref dev -f validate_only=true
```

该模式运行同一套 preflight、Java、前端、脚本、文档和敏感数据检查，以及 Daemon 五平台矩阵，
但整个镜像发布 job 会被跳过；它与发布使用独立并发组，不会取消同分支正在进行的镜像发布。
Java 分片用 JDK 21 执行 Maven `test`。分片器按 [`java-test-durations.json`](../../scripts/dev/ci/java-test-durations.json) 中各测试类在 CI 分片里的平均耗时均衡分配，只排除已分配给其他分片的测试类；没有耗时记录的新测试类按中位数估算，未发现的测试仍按 Surefire 默认规则运行。
测试类大量增减或分片耗时明显失衡时，取最近几次成功的完整运行重新生成耗时数据。生成器只统计八个 Java 分片 job 中 Surefire 报告的类耗时，每份日志都必须包含全部分片；发行包门禁用 JAR 复跑的启动测试不计入：

```bash
gh run view <run-id> --log > run-<run-id>.log   # 每个 run 各执行一次
node scripts/dev/ci/plan-java-shards.mjs --generate-durations scripts/dev/ci/java-test-durations.json run-*.log
```

分片先安装 PostgreSQL 17 客户端，再后台安装 FFmpeg 和探针所需的开发库，同时用 Maven `process-test-classes` 编译主代码和测试代码，并打出下游测试依赖的 test-jar。
之后的 `test` 沿用这些编译结果；控制协议的 Java 代码在 `.proto` 更新、源文件集合变化或 protoc 版本变化时重新生成，输入不变时跳过生成。
这些包文件由 [`apt-package-cache`](../../.github/actions/apt-package-cache/action.yml) 缓存，键取自 apt 解析出的文件名、大小和摘要：命中时安装不再从 Ubuntu 镜像下载，任一包版本变化则换用新键；Linux 归档烟测安装宿主库时也使用它。
安装成功并构建 `kk-studio-heif-probe` 后才执行测试；等待安装不另设时限，镜像较慢时分片只会变慢。安装失败或安装进程未报告结果就退出时，会输出安装日志并阻断该分片；安装成功时，等待步骤以折叠分组显示安装日志和耗时。上传测试由 Studio 探测真实图片尺寸。
各工作流中使用 apt 的 Linux x64 任务先运行 [`ubuntu-mirror`](../../.github/actions/ubuntu-mirror/action.yml)：AWS 托管 runner 默认的区域 EC2 Ubuntu 源下载缓慢，该步骤把它换成 Azure runner 使用的 `azure.archive.ubuntu.com`，其余备用源和 arm64 的 ports 源保持不变。
发行包门禁执行 Java 静态检查，并用 `-Pdistribution -DskipTests package` 只构建一次带内嵌 React 产物的 Fat JAR。
启动烟测使用同一个 JAR、可丢弃 PostgreSQL 17 与私有 MinIO，验证当前空库能通过正常生产入口启动并提供健康检查与模型目录 API。
V1 与当前基线不同的已有数据库必须在 Flyway 校验阶段拒绝，且表数据、迁移历史与结构均保持不变。

发行包门禁查询当前 attempt 的 job 列表，等全部八个分片报告成功后，从同一个 workflow run 下载分片产物，按模块合并 JaCoCo 执行数据，再检查各模块的规则和 ChatSpace 跨模块覆盖率。
GitHub 的 attempt 列表可能包含同 run、同提交中未重跑的成功分片；固定名称的覆盖率产物不按 attempt 区分，也不校验 attempt 来源。有测试的模块缺少执行数据会阻断门禁。需要重新执行所有分片并获取独立产物时，请启动新的 workflow run。
非 PR 的 Java 门禁通过后上传仅含 `app.jar` 及版本/提交/SHA256 清单的 `kk-studio-app-<commit-sha>` artifact。
`main` publish 只下载同 run、同 SHA 的该 artifact，
校验版本、提交与文件摘要后选择 `deploy/local/Dockerfile` 的 `verified-artifact` 阶段构建镜像，
仅用独立 `heif-probe-src` context 提供同一提交的探针 C 源文件，不重新构建应用 JAR；`dev` 仍从源码 context 使用默认 `source` 阶段。
`validate frontend` 执行 lint、测试与浏览器基座严格类型检查、覆盖率和生产构建。两个独立的 Playwright 分片并行运行 Chromium 浏览器套件；任一门禁失败均阻断发布。
覆盖率报告保存在 `frontend-diagnostics`，浏览器诊断按分片保存在 `frontend-browser-<shard>`，失败时的 artifact 名称另带 `-attempt-<run-attempt>`。这些产物保留 7 天。
Unix 脚本回归在完整 repository 测试中以系统 Bash 运行；macOS 安装与归档契约由其矩阵的系统 Bash（macOS 为 3.2）
步骤覆盖，不以 Homebrew Bash 的结果替代系统自带版本。
Daemon 的持续集成由 [daemon-ci.yml](../../.github/workflows/daemon-ci.yml) 负责，检查 Go 格式、vet、staticcheck、测试与目标平台构建；其平台清单和命令以 [`daemon/README.md`](../../daemon/README.md) 为准。扩展宿主测试使用 Node 内置 `node:test`。非 `main` 分支的 push 以及各分支的 PR 按路径触发独立 Daemon CI；`main` push 由 `docker-publish` 调用，tag push 则复用同一提交的 `main` 发布结果。
Java job 的 Maven 依赖缓存沿用 setup-java 的键，即全部 `pom.xml` 的摘要；任一 `pom.xml` 变化（包括升级版本）时按键前缀恢复最近一次缓存，只下载变化的依赖，避免所有 Java job 同时全量下载而被 Maven Central 限流。仓库预检中的 Protobuf 生成测试只恢复同一缓存，不把测试夹具的少量依赖写回共享缓存。回退恢复会把旧版本依赖带入新缓存；缓存明显变大时，删除 `setup-java-Linux-x64-maven-` 前缀的全部缓存，下一次运行会全量下载一次并重新积累。
Go 缓存键包含平台、架构、Linux runner 镜像、Go 版本与 `daemon/go.sum` 摘要，每个平台由 Daemon CI 的 test job 写入。Java 分片只恢复同一个 Linux x64 缓存来编译 kk-cli 与 Go 对端，其余 job 不读写此缓存。所有执行测试的 `go test` 都带 `-count=1`：缓存只节省编译时间，每次 CI 仍实际运行全部 Go 测试。

数据库维护脚本的集成测试使用独立的 PostgreSQL 17 容器。CI 显式安装 17 版客户端并将其
bin 目录置于 PATH 首位，不依赖 runner 默认版本。本地运行 [scripts/ops/tests](../../scripts/ops/tests) 时，
`psql`、`pg_dump`、`pg_restore`、`createdb`、`pg_isready` 必须来自同一主版本且不低于 17；
测试在创建容器前检查工具链，不兼容时直接失败，不跳过数据库回归。

### Daemon 安装与发行归档回归

在仓库根运行 `node --test scripts/daemon/tests/*.test.mjs`，覆盖 Unix/Windows 安装器契约、受管更新、
下载校验、发布打包和归档验收。Unix PTY 用例需要宿主 `python3`：它只用标准库 `pty` 让安装器在真实
TTY stderr 下运行（stdin 仍重定向），属于测试依赖，产品运行时不依赖 Python。Fixtures 替代网络与服务管理命令，
验证 SHA256 校验、发行版本匹配、受管身份判定、首次绑定与重装的锁顺序、绑定码经 stdin 传给 CLI、更新保留绑定，以及卸载时保留或按需删除卡片数据。

[scripts/daemon/prepare-release.sh](../../scripts/daemon/prepare-release.sh) 根据[运行时清单](../../daemon/runtime-manifest.json)
选择固定的 code-server `4.150.0-kk.1` 上游资产：Linux AMD64/ARM64、macOS AMD64/ARM64、Windows AMD64。
脚本校验上游 SHA256 并解包，再用 Python 3.11+ 标准库写入 `KK Studio Dark` 主题文件和内建主题扩展的注册项。启动配色和工作台就绪信号由受管 code-server 原生提供。用 Node 24 和 `npm ci --ignore-scripts` 从锁文件构建生产 bridge，打包到
`runtime/localagent/bridge.mjs`，包含上游 license/notice。归档复用 `runtime/code-server/lib/node`
（Windows 为 `node.exe`）；`runtime-manifest.json` 保留该平台 code-server URL/SHA256、精确 Node 版本及 Node
许可证 URL/SHA256。发行元数据另记 overlay 和最终归档摘要。安装器校验最终归档，包含上述所有文件；宿主无需 Go、Node、JDK 或 Python。

归档烟测检查主题文件和运行时能否在目标平台加载。首屏颜色、用户主题优先级和 `kk-studio.ide.workbench-ready` 必须另用[真实 IDE 与 Daemon 验收](#真实-ide-与-daemon-验收)验证。

[docker-publish](../../.github/workflows/docker-publish.yml) 的 `stage daemon release` 在 `main` push 与 `validate_only` 运行中以根 POM 版本作为 tag，校验版本对齐后在各自的目录并行构建五平台归档并分别校验 SHA256，上传为保留 30 天的 `daemon-release-<commit-sha>` artifact；`smoke daemon archive` 随后在五个宿主平台原生烟测。归档构建与烟测不阻塞镜像发布，但任一失败都会使该 run 失败。
tag 推送后，[daemon-release](../../.github/workflows/daemon-release.yml) 不重新构建：它以[同一提交的 `main` 镜像发布](deployment.md#发布产物与凭据边界)所在的整体成功 run 作为前置门禁，检查 tag 与版本对齐、扫描完整 Git 历史，再从那次 run 下载归档，核对 SHA256 以及元数据中的 tag、提交与归档摘要；只有具写权限的 publish job 再次下载、校验并创建 Release。手动运行该工作流时只做同样的核对，不打 tag 或发布。原生烟测用 `kk-cli --version`、归档文件名、运行时清单与 IDE 扩展版本交叉核对，并用包内 Node 验证 Node 版本、许可证摘要与 bridge。
归档保留 IDE 工作区搜索和快速打开所需的 `@vscode/ripgrep-universal`。烟测用归档自带的 Node 从
`runtime/code-server/lib/vscode` 解析并加载该包，确认 `rgPath` 指向归档内 code-server 运行时中的文件，并执行
`--version`。Windows 使用 `windows-latest` runner 默认的 Windows PowerShell 运行
[scripts/daemon/smoke-archive.ps1](../../scripts/daemon/smoke-archive.ps1)，不单独运行 PowerShell 7 矩阵。
该步骤只做归档烟测，不执行安装。没有 `act` 时，可在本地构建容器用同一 `prepare-release.sh`，再在对应的临时容器中运行归档 smoke。Linux/amd64 安装生命周期还可执行：

```bash
# 在 Linux 构建容器内，从 daemon/ 编译 A1 的测试二进制到候选暂存目录。
CGO_ENABLED=0 go test -c -o /staging/localagent.test ./internal/localagent
# 宿主只编排本地容器，不运行候选二进制。
KK_LOCALAGENT_TEST_BINARY=/staging/localagent.test scripts/daemon/smoke-candidate.sh \
  "/staging/a/kk-cli-v${version}-linux-amd64.tar.gz" "/staging/b/kk-cli-v${version}-linux-amd64.tar.gz"
```

两个归档来自不同候选构建、使用同一版本，且各有相邻的 `.sha256`。`--help` 列出 Docker、工具镜像和 Z0
可信 HTTPS 测试栈的前置条件。Z0 栈绑定卡片后，smoke 停止原 Daemon，通过 [stack-bind.mjs](../../scripts/dev/verify/e2e/lib/stack-bind.mjs) 为该卡片签发新绑定码，在容器内以 `KK_STUDIO_BIND_CODE` 传给 `install.sh install --studio https://daemon-ingress:8443`（另传卡片 UUID 和候选版本）。发行下载与 `systemctl` 使用临时测试桩，安装器仍调用包内真实 `kk-cli`。

smoke 等待 READY，使用受管程序的绝对路径检查版本，再用安装后的 Node/bridge 运行 A1 集成测试。更新到第二个候选归档后，检查变更文件的 SHA256 与重新 READY；卸载后检查 `lib/` 已移除且 `daemon.json`、`daemon.token` 内容未变。此路径不测试真实模型、Studio 在线更新的远端发布编排或原生服务管理器。

Windows 安装器与受管更新的源码契约由上述 Node 测试覆盖；它们不注册真实 ScheduledTasks。

`npm --prefix frontend run test:install:windows` 是 Windows 上的手动入口，验证一行安装命令的 UTF-8、失败传播、绑定码的环境变量传递与清理；当前 CI 不调用它。后端 `EnvironmentInstallScriptsTest` 断言包装脚本的文本契约，包括私有暂存、按版本调用安装器、非回环 HTTP 拒绝脚本及响应不含凭据。该测试不执行包装脚本或注册任务。

依赖真实 Windows 安全主体与 ScheduledTasks cmdlet 的安装夹具只能在 Windows 宿主上手动运行。
`daemon-ci` 的 `windows-latest` job 跑 Go 测试；Daemon 发布的 Windows 门禁是上述归档 smoke，
不是在 5.1 与 7 上各跑一遍安装。

### 跨语言 UPDATE 命令

Java 与 Go 使用共享控制协议 golden fixture 验证 UPDATE 编码；命令只包含操作 ID 和目标版本。

### Mux 跨端互操作

```bash
npm --prefix frontend ci
export JAVA_HOME=/usr/local/opt/jdk21  # 或本机 JDK 21 路径
./scripts/dev/verify/mux-interop.sh
```

脚本临时构建 Go 对端，通过进程标准输入和输出分别连接 Java 与浏览器使用的 TypeScript Mux 实现，无需启动服务。
两组测试覆盖明文、Noise 双角色与认证、双向开流、大载荷流控、半关闭及 `RST` / `GOAWAY`；还验证慢消费者和 `relay` 内嵌 Noise 会话。
单独运行 Java 或前端测试且未设置 `MUX_INTEROP_PEER` 时，仅跳过需要 Go 对端的用例，仍校验共享确定性向量。

Go Mux 对端经 Java 中转的独立探针（随机回环端口，无数据库）：

```bash
KK_RELAY_CROSS_LANGUAGE=1 mvn -q -pl platform/daemon-server -am \
  -Dtest=RelayBridgeCrossLanguageTest -Dsurefire.failIfNoSpecifiedTests=false test
```

受管 Temp 的三端场景由 `TempFileRelayPostgresIntegrationTest` 通过生产 `/ws/client`、`/ws/daemon` 与真实 PostgreSQL 验证。TypeScript 先通过 `/ws/client` 请求 `file-grant` 并等待结果，再传输超出初始流窗口的文件；Daemon 通过 `capabilities` 报告，Studio 只登记一次回执。测试也覆盖失败不发布、重放与查询、原字节读取、错放置、过期、移除和离线。归档经 Web HTTP 入口调用 Platform 归档服务，再经 Web relay 适配器从同一真实 Daemon 读取，拒绝被改动的原件；同一会话和回执的两个并发请求返回同一 Blob ID，只保留一个 Session 持有，两次暂存上传均交付清理。宿主下线、回执清理后，仍可重放归档和下载原字节。对象存储使用内存 S3 测试替身。`TempUploadReceiptHarnessAdmissionPostgresIntegrationTest` 覆盖 Harness 发送准入、回滚、重放与并发消费。需要 Docker；依赖安装和 JDK 设置同上。

```bash
KK_TEMP_INTEROP=1 mvn -q -pl web -am \
  -Dtest=TempFileRelayPostgresIntegrationTest,TempUploadReceiptHarnessAdmissionPostgresIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

## Java 质量检查

### Spotless

`validate` 阶段执行 Spotless Maven Plugin `2.43.0`：Google Java Format `1.18.0`（`GOOGLE` style）、
`removeUnusedImports`，import order 为 `#,,fun.fengwk.kkstudio,javax,java`。

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp spotless:check
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl <changed-module> spotless:apply '-DspotlessFiles=.*(Foo|Bar)\.java'
```

`spotless:apply` 会修改源码；`<changed-module>` 限定变更模块，`spotlessFiles` 用正则进一步限定
实际改动的文件。示例匹配 `Foo.java` 与 `Bar.java`，不是逗号分隔的 glob；同名文件较多时应包含包路径。
只指定模块仍会格式化该模块全部 Java 文件，不用于普通开发切片。

### Checkstyle

`validate` 阶段执行 Checkstyle `3.3.0`，读取根目录 [checkstyle.xml](../../checkstyle.xml)，包含
test source 且 `failsOnError=true`。扫描范围限定为模块的 `src/main/java` 与 `src/test/java`；
`target/generated-sources` 下的 protobuf 等生成代码不参与，避免生成物导致同一命令在重复运行时失败。
规则集中在两类：代码体内使用 import 而不是全限定类名；`if`、`else`、`for`、`while`、`do`
等控制流必须带 braces。

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp checkstyle:check
```

### JaCoCo

根 [pom.xml](../../pom.xml) 的 JaCoCo 为测试 JVM 注入 agent，在 `test` 阶段生成各模块的
`target/site/jacoco/`。配置了 `check` 的模块在 `verify` 阶段执行覆盖率门禁；
检查范围、元素口径（CLASS/PACKAGE）与阈值以对应模块 POM 为准，定向测试报告只代表选中的集合。
Harness 的公共 Runtime 与 Builtin Driver 分别由 [`harness/runtime/pom.xml`](../../harness/runtime/pom.xml)
与 [`harness/agent-builtin/pom.xml`](../../harness/agent-builtin/pom.xml) 持有各自的关键类门禁，不跨模块合并覆盖率。

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl web -am verify
find . -path '*/target/site/jacoco/index.html' -print
```

覆盖率门禁由各模块 POM 声明；CI 在 Java `verify` 后执行相应门禁。
ChatSpace 的 HTTP、会话、目录树、共享、定时与撤权路径主要由 `web` 集成测试执行，
因此 [`apps/chat-space/pom.xml`](../../apps/chat-space/pom.xml) 的门禁合并本模块与 `web` 的执行数据，
在 reactor `verify` 之后运行：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -pl apps/chat-space \
  jacoco:merge@merge-chat-space-coverage jacoco:check@check-chat-space-merged-coverage
```

关键逻辑改动查看本次报告的行覆盖率与未覆盖路径，分支覆盖率作为参考；
低于模块配置的门禁会使 `verify` 失败。不要把静态检查、跳过测试或其它平台的结果算作本次覆盖。
Harness 的公共内核与 Builtin Driver 分属 [`harness/runtime`](../../harness/runtime) 与
[`harness/agent-builtin`](../../harness/agent-builtin) 两个模块，
模型执行、MODEL Work 与自动压缩的契约和定向测试入口见 [Harness Agent Builtin](../modules/harness-agent-builtin.md)。

### Fat JAR

根 POM 的 reactor 当前是 [`common`](../../common)、[`mux`](../../mux)、[`schema`](../../schema)、
[`work`](../../work)、[`harness`](../../harness)、[`platform`](../../platform)、[`apps`](../../apps)、
[`plugins`](../../plugins)、[`web`](../../web)。需要可运行产物时：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp -Pdistribution -pl web -am clean package
```

`distribution` profile 在 `prepare-package` 安装 Node 与 npm、对 [`frontend/`](../../frontend/) 执行
`npm ci` 与 `npm run build`，并把产物打进 `BOOT-INF/classes/static`；未启用该 profile 的 `test` 和 `package` 不构建前端。启动命令见
[构建可运行产物](deployment.md#构建可运行产物)。

## Frontend 检查

脚本绑定见 [frontend/package.json](../../frontend/package.json)：

```bash
npm --prefix frontend ci
npm --prefix frontend run test
npm --prefix frontend run lint
npm --prefix frontend run typecheck
npm --prefix frontend run typecheck:test
npm --prefix frontend run build
npm --prefix frontend run coverage
```

| 命令 | 行为 |
| --- | --- |
| `run test` | `vitest run`：jsdom 单元与组件测试 |
| `run test:browser` | Playwright Chromium 全量离线浏览器回归（CI 门禁），运行全部具名 project |
| `run test:layout` / `run test:pane` | 定向运行 `layout` / `pane` project |
| `run lint` | `eslint .`：TypeScript、React hooks 与分层 import 规则 |
| `run typecheck` | `tsc -b`：生产源码与构建配置的严格类型检查 |
| `run typecheck:test` | 单元测试、浏览器用例与基座的严格类型检查 |
| `run build` | `tsc -b && vite build` |
| `run coverage` | `vitest run --coverage`：v8 报告与阈值门禁 |

[vite.config.ts](../../frontend/vite.config.ts) 定义 coverage 范围与阈值，报告在 `frontend/coverage/`。
[test-setup.ts](../../frontend/src/test-setup.ts) 为每个测试清空 localStorage、固定 `zh-CN`，并为
ResizeObserver、DOMMatrix、SVG geometry、Canvas 2D、dialog、scrollIntoView 与 React Flow layout 提供确定性 stub。

### 浏览器回归

首次运行先在 `frontend/` 执行 `npx playwright install chromium`。用例位于 `frontend/browser-tests/*.pw.ts` 与
`*.browser.ts`，[`playwright.config.ts`](../../frontend/playwright.config.ts) 按具名 project 划分（layout、pane、
install、plugin、composer-editor、compaction、subagent-tree、mutation-review、account-settings、tool-card）。
[`vite.browser.config.ts`](../../frontend/vite.browser.config.ts) 把真实组件与全部 harness 以多页模式预构建到
`reports/browser-site/`，Playwright 通过 `preview:browser` 在 loopback 5174 端口提供静态页面；harness 只使用离线
fixture，不访问 Backend、数据库或真实模型。用例中的应用事件 WebSocket fixture 通过明文 Mux `events` 流模拟服务端，验证真实浏览器 Mux 客户端与应用事件 JSON 定界。
[`chat-space-thread-route.pw.ts`](../../frontend/browser-tests/chat-space-thread-route.pw.ts) 从生产 ChatSpace 入口验证已有 Thread 的发送：自有 Builtin 可覆盖 Model/Variant 或 ModelGroup，自有 Local 可单独覆盖 model 或 effort，共享 Agent 不发送覆盖。同一用例文件以离线 HTTP 响应验证共享 Local 执行根的 `/compact`：空闲且查询结果可用时发送 head CAS；能力缺失、服务端不可用、忙时和只读子窗格不发起压缩。Daemon 原生压缩不在这组浏览器回归内。

```bash
npm --prefix frontend run test:browser
npm --prefix frontend run build:browser
(cd frontend && npx playwright test --project layout browser-tests/model-browser.pw.ts)
```

定向运行前先执行 `build:browser`。并行验证用 `KK_BROWSER_PORT` 指定独占端口，构建与 Playwright 使用同一值。
调试时单独运行 `build:browser` 与 `preview:browser`，再访问 `http://127.0.0.1:5174/browser-tests/<harness>.html`。
首轮失败时，各 project 的报告目录（如 `reports/layout/`）保留 `trace.zip` 与失败截图，在 `frontend/` 执行
`npx playwright show-trace <trace>` 可检查时间线、DOM 快照、网络请求与控制台。

改动前端如果影响 API 契约、首发顺序或 usage 语义，需要同步更新 [E2E](#e2e) 矩阵 case 与分类说明。

### 非安全源验证

在 Linux x86_64 上从仓库根目录运行 [L1 探针](../../scripts/dev/verify/l1-lan-probe/run.sh)：

```bash
scripts/dev/verify/l1-lan-probe/run.sh
```

需要本机 Docker、Node/npm、已缓存 Daemon 依赖的 Go，以及已安装的 Playwright Chromium Headless Shell（可用 `L1_CHROMIUM` 指定可执行文件）。
`L1_IMAGE` 可指定本机已有的 Linux 镜像，需能运行 Chromium，并带 Node、Bash、curl 和 iproute2；默认使用 `my-cc-env/dev:latest`，不会拉镜像。
探针只下载并校验运行时 manifest 里的 `linux-amd64` code-server 发行包，以及所需的 npm 依赖。浏览器与服务在同一个临时 Docker 内部网桥容器，
仅使用合成数据，不发布宿主端口。`localhost` 只在 Chromium 的解析规则中指向同一个网桥 IP，服务不另开监听；两个 IDE 工作区和浏览器上下文相互独立。
每次运行的 `reports/l1-lan-probe/<运行名>/` 包含 `results.json`、IDE 截图/控制台、发行包校验、监听地址和清理记录。

Chromium `151.0.7922.34`、code-server `4.146.0-kk.2` 三次运行的实测结果：

| 能力 | 网桥 IP HTTP（非安全源） | `http://localhost` |
| --- | --- | --- |
| `isSecureContext` | `false` | `true` |
| WebSocket、双标签、BroadcastChannel | 可用；收到固定回包和跨标签回复 | 可用 |
| `crypto.randomUUID` / `crypto.subtle` | 不可用；`randomUUID is not a function` / `undefined (reading 'digest')` | 可用 |
| Web Locks / Service Worker | 不可用；`undefined (reading 'request')` / `undefined (reading 'register')` | 成功持锁 / 注册并激活 |
| SHA-256、HTTP 上传、Temp 原子发布 | Noble 纯 JS 摘要与服务端回执一致；最终原件匹配且无 `.part` | Web Crypto 摘要与 Noble、服务端回执一致；同样完成发布 |
| 读时缩图 | 720P、1080P、ORIGINAL 分别为 1280×720、1920×1080、2560×1440；原件摘要不变 | 同左 |
| RTC DataChannel | `getStats()` 选中 `prflx/udp → host/udp`，状态 `succeeded`，收到上传回执 | 同左 |
| IDE 加载、打开/编辑/保存、搜索、集成终端 | 两次可用，校验了磁盘文件、搜索命中和终端输出；一次加载后出现工作台 JSON 解析错误，打开、搜索和终端均超时 | 一次可用；两次同样在 JSON 解析错误后超时 |
| IDE Markdown 扩展 Webview | 不可用；控制台：`'crypto.subtle' is not available so webviews will not work` | 工作台正常的那次可用，预览 iframe 渲染了合成正文 |
| IDE 刷新恢复 | 工作台正常的两次均自动恢复并读回已保存内容 | 工作台正常的那次自动恢复并读回已保存内容 |

两组都会间歇出现工作台 JSON 解析错误（控制台为 `SyntaxError: Expected ... in JSON`），`4.146.0-kk.1` 同样出现，原因未确定；出现后该工作台不再读到文件内容。刷新时的编辑器自动恢复与文件是否已保存是不同的行为。经 Studio 网关的生产 IDE 链路由 `IdeProductionChainAcceptanceTest` 验证。
RTC 结论只覆盖同一隔离容器内、无 STUN/TURN 的路径。未测真实局域网多设备、可信 HTTPS、其他浏览器、生产 IDE 网关/Mux 或冻结标签后的 epoch 裁决。

## Compose、静态资源与文档门禁

```bash
docker compose -f deploy/local/compose.yaml config --quiet
COMPOSE_PROFILES=canvas-test docker compose -p kk-studio-canvas-test -f deploy/test/compose.yaml config --quiet
COMPOSE_PROFILES=app docker compose -p kk-studio-canvas-test -f deploy/test/compose.yaml config --quiet
COMPOSE_PROFILES=reliability docker compose -p kk-studio-reliability -f deploy/test/compose.yaml config --quiet
./scripts/dev/verify/e2e/distributed.sh verify
```

[`scripts/dev/verify/e2e/distributed.sh verify`](../../scripts/dev/verify/e2e/distributed.sh) 只静态校验双节点 Compose config 与网络不变量，不启动容器。
[`scripts/dev/verify/smoke/offline-workspace.sh`](../../scripts/dev/verify/smoke/offline-workspace.sh) 把配置检查、镜像构建、常驻依赖 health、非 root runtime、PostgreSQL、一次性
`minio-init` bucket 初始化与 HTTP mock smoke 组合成一个可清理入口；不启用 app 时只等待常驻依赖 `healthy`，再用
`compose run --rm` 执行初始化。`--with-app` 验证 Canvas 持有的 Blob、Canvas revision 与 typed command
变化集、signed GET、fake Function、容器内 OpenCLI fake Hub 与离线工作区。
离线 ChatSpace smoke 通过产品 Session 创建接口连同首条输入原子创建执行根，并等待该 Thread 收敛；Canvas 使用 `CREATE_NODE`、
`SET_NODE_FUNCTION` 和语义组前置条件。完整检查与清理语义见 [deploy/test](../../deploy/test/README.md)。

Fat JAR 的 static 资源由 `-Pdistribution` 的前端工具链、clean 与 resources 三个插件准备；CI 的
[app-artifact.mjs](../../scripts/dev/ci/app-artifact.mjs) 再校验 JAR 含 `BOOT-INF/classes/static/index.html`
与 assets。文档、敏感数据与 Git 空白检查：

```bash
node scripts/dev/verify/e2e/run-matrix.mjs --docs
node scripts/dev/verify/repository/check.mjs
node scripts/dev/verify/repository/check-sensitive-data.mjs
git diff --check
```

[scripts/dev/verify/repository/check.mjs](../../scripts/dev/verify/repository/check.mjs) 负责固定文档布局、Markdown 链接、H1、源码
路径，并统一执行架构边界：平台业务包、apps 与 plugins 只可使用公开的 Harness 包，`spi.store` 与
Builtin 存储端口只对平台引擎适配包和组合根开放；Java 源码 SQL 中的表名按唯一前缀映射校验归属；平台组合根、
执行准入、无 Redis 与无 LangChain4j 等约束也在同一入口维护。规则的拒绝与放行由
[repository tests](../../scripts/dev/verify/repository/tests/) 统一覆盖。
[check-sensitive-data.mjs](../../scripts/dev/verify/repository/check-sensitive-data.mjs) 扫描
tracked 文件与非 ignored 未跟踪文件，覆盖高置信密钥、Webhook、个人绝对路径和已知私有环境标识；
命中时只输出规则与 `path:line`，不要回显完整敏感值。该入口不扫描 Git 历史；历史由 Daemon Release 的
[check-sensitive-history.mjs](../../scripts/dev/verify/repository/check-sensitive-history.mjs) 审计，覆盖全部 refs
与公开 PR refs。上一个发布 tag 可达的历史已随该次发布通过门禁或人工复核，因此只有之后新出现的高置信度
命中或扫描不完整才阻止发布；工作流必须能解析到前一个发布 tag，缺失时拒绝继续发布。
脱敏报告仍列出全部历史命中。

## E2E

从仓库根使用 [scripts/dev/verify/e2e/run.sh](../../scripts/dev/verify/e2e/run.sh)。先查 API case 的 ID 和 `requires`；这两条命令不启动测试栈：

```bash
./scripts/dev/verify/e2e/run.sh --list
./scripts/dev/verify/e2e/run.sh --docs
```

运行前设置 `JAVA_HOME_21`、启动 Docker，并执行 `npm --prefix frontend ci`。首次运行 UI 时，在 `frontend/` 执行 `npx playwright install chromium`。默认运行免费 L1 API；只验证附件上传契约时不传 `--with-canvas-storage`，单跑 UI case 用 `--ui --only`：

```bash
./scripts/dev/verify/e2e/run.sh
./scripts/dev/verify/e2e/run.sh --level L1 --only canvas.storage_upload_contract
./scripts/dev/verify/e2e/run.sh --ui --only ui.chat-space.thread.snapshot_reload
```

真实图片和附件工具用例会向真实 Provider 发请求，可能计费。取得付费授权并配置下文所需凭据后，再按用例选择：

```bash
./scripts/dev/verify/e2e/run.sh --real --with-canvas-storage --only real.image_input.openai_responses
./scripts/dev/verify/e2e/run.sh --real --with-tools --with-canvas-storage --only tool.read_turn
```

| Flag | 语义 |
| --- | --- |
| `--rebuild` | Java 21 clean package 并重启 backend/frontend；带 tools 时也用 Go 1.27.4 构建并重启 Daemon |
| `--real` | 启用可能计费的真实 Provider case；默认同步并检查全部四组完整 `TEST_*_BASE_URL` / `TEST_*_API_KEY` |
| `--real-model <idSuffix>` | 隐含 `--real`，只同步并检查所选模型对应的一组 credential pair，并将所选模型用于真实模型 case，包括 UI、stop、branch 与 Tool；可用值见「真实 Provider 与付费边界」。该选择不绕过 Tool、UI、存储等 capability 前置条件 |
| `--results-only` | 隔离付费验收只保留固定 case ID、状态、耗时和计数；须与真实模式并用，可叠加 `--ui` |
| `--with-tools` | 启动 Daemon，启用依赖 READY Environment 的 case（包含通过 `fs.read` 校验 cwd 的 ChatSpace 会话创建）；`daemon.ready` 校验能力目录，包括 `find` 对应的 `fs.find-files` |
| `--with-branch` | 启用 branch case，并自动打开 `--real`；与 `--real-model` 并用时 branch 使用所选模型 |
| `--with-canvas-storage` | 打开附件存储用例的能力门槛，不隐含 `--real`。`real.image_input.*` 另需 `--real`，`tool.read_turn` 还需 `--with-tools`；L1 的 Session/Canvas Blob 契约不需要此开关；创建会话的用例仍需 READY Environment |
| `--with-canvas-function` | 启用 fake Canvas Function，隐含 storage、rebuild 与 `KK_STUDIO_CANVAS_FUNCTION_FAKE_ENABLED=true`；与 `--ui` 组合时同时启用 ChatSpace Canvas fake 链路 UI 用例，该用例在 UI 添加 `fake-image` 节点、编辑提示词并运行，验证保存与生成图片，不会提交付费 Function |
| `--distributed` | 启停 [deploy/distributed](../../deploy/distributed) 双节点 mock topology，不与 `--real`、`--with-tools`、`--with-branch`、`--ui`、`--with-canvas-*` 组合；`distributed.z0_browser_daemon_rtc` 和 `distributed.z0_browser_target_change` 是 API case 内的 Chromium 验收，不需要 `--ui`，需先安装 frontend 依赖和 Chromium |
| `--ui` | 构建生产前端静态资源，由 Vite Preview 同源代理 API/WebSocket，再在 API 矩阵后执行 Playwright 工作台用例。免费模式包括 G2a 双用户资产共享、Builtin 发送和撤权；截图并入同一 run |
| `--only CASE_ID` | 只运行指定 API 或 UI case，可重复；UI case 需同时传 `--ui`，可混选 API 与 UI |
| `--level L1\|L2\|L3\|L4\|L5` | 过滤 API level，可重复；UI 不受此过滤器影响 |
| `--list` / `--docs` | 列出完整已注册的 API case、level 和 `requires`；`--docs` 另打印逐项契约。不启动栈或运行 case，也不列出 UI case。与 `--real-model` 并用时仍展示完整 inventory，不因模型选择裁剪清单 |

### 双节点 `--distributed` 栈

`run.sh --distributed` 仅在工作树干净且 App、Daemon 镜像的 `org.opencontainers.image.revision` 都等于当前 Git HEAD 时复用。镜像缺失、未标记、版本不匹配或工作树有未提交改动时，入口说明原因并构建两个镜像；未提交改动构建出的镜像不能在干净工作树上自动复用。手动用 `distributed.sh up --skip-build` 可显式跳过构建，由调用方确认镜像版本。

运行分布式用例前执行 `npm --prefix frontend ci` 并将 `JAVA_HOME=/usr/local/opt/jdk21`（或本机 JDK 21 路径）设为环境变量。`distributed.sh up` 为本次运行生成临时 CA 和服务端证书，经受信 HTTPS 申请绑定码，再通过标准输入交给真实 `kk-cli daemon bind`；三张卡片只写入各自的 Daemon 私有卷。普通 HTTP API 默认绑定 loopback `18082`/`18083`，独立 TLS 入口默认绑定 `18482`/`18483`。宿主上的预签名上传通过 MinIO 专用入口访问 `127.0.0.1:19001`，两侧 App 仍不共享网络。端口、TLS、named volume 与手动生命周期见[部署与运行](deployment.md#deploydistributed双节点零-app-to-app-网络栈)。

API 矩阵分成 L1 免费 API 契约、L2 真实 Provider 文本/推理/图片输入、L3 真实分支、L4 Environment/Tool/approval、L5 双节点分布式。L5 覆盖共享状态、路由投影、数据库断连 fail-closed、优雅排空、进程崩溃/Daemon 重启边界，以及可信中转、浏览器连接、目标变化和非 owner 宿主准备。进程崩溃用例在首个工具 attempt 执行时记录快照中的 `executionId`，确认接管后保留同一条未确认退出摘要。可信中转用例在节点 A 的 `/ws/client` 发起请求，连接目标 Daemon，验证内层 Noise `file` 上传与 Temp 回执。浏览器 Z0 用例由真实 Chromium 连接 A 的 `/ws/client`，分别验证向 B 当前 READY Daemon 的 P2P DataChannel FILE 上传，以及强制 answer 失败后经 Relay 完成上传；每个被测上传恰好一次 file-grant 请求和响应、一次 FILE OPEN，且在 B 上生成回执；直连测量前用独立操作保持中继流活跃以等待 P2P，失败 answer 不传输 DataChannel 记录。它还在 FILE 获得接受后关闭浏览器事件路由，确认恰好一次 FILE OPEN、无回执且用户可见错误。目标变化用例在 FILE OPEN 前暂停浏览器，由 Daemon C 接替 Environment B 的 Daemon B；原操作收到 `TARGET_CHANGED`，不打开 FILE、不产生回执、不隐式改路由。用新的 operationId 和授权请求后才可在新实例成功。运行这些 L5 回归：

```bash
./scripts/dev/verify/e2e/run.sh --distributed \
  --only distributed-trusted-relay \
  --only distributed.z0_browser_daemon_rtc \
  --only distributed.z0_browser_target_change
./scripts/dev/verify/e2e/run.sh --distributed --only distributed.host_preparation_non_owner
```

首次运行 Chromium Z0 用例前，在 `frontend/` 执行 `npx playwright install chromium`；单跑时分别使用对应的 `--only` case ID。报告中的 `z0-browser-daemon-rtc.json` 保存目标实例、file-grant/FILE OPEN/结果计数、DataChannel 记录数、路由及回执或错误；`z0-browser-target-change.json` 保存转移前后实例和 fresh grant 结果。

`distributed.host_preparation_non_owner` 以 `environment_connection` 的 READY 租约确认 distributed-a 当前 owner，并将其 UUID 与 `cluster_node` 中 app-a 的有效登记 origin 对照；然后经带 B 自身登录 cookie、Origin 与 `Idempotency-Key` 的请求直达 app-b，创建 `cwd=/workspace` 的空 Session，再单独提交 Builtin turn。用默认确定性 mock（不触发工具专用 prompt），轮询 B 的持久 Thread 到达 `IDLE`/`TURN_END`，并在 A 验证相同关闭结果及 Environment 租约代次未变；结束后尽力删除 Session、归档 ChatSpace、清理临时 Harness 资产，并恢复出站白名单。

使用 `./scripts/dev/verify/e2e/run.sh --distributed --only distributed.z0_cli_env_exec_cp` 验证真实 `kk-cli` 在不同 Studio 节点持有的两台 READY Daemon 之间执行命令和复制文件。免费 mock 驱动真实 `shell` 工具；脚本验证跨节点 `env exec` 完成一次且只留下一个副作用标记，`env cp` 返回 `COMPLETE` 回执，目标文件字节与源文件一致，并确认源文件保留。`z0-cli-env-exec-cp.json` 记录节点 owner、shell 状态及这些 CLI 结果。该用例不判断数据经过 P2P 还是 Relay；真实 Chromium 的 `distributed.z0_browser_daemon_rtc` 单独验收直连与 Relay 两种上传路径。

API inventory 以 `--list` / `--docs` 为准；`--only` 和 `--level` 只筛选用例，不会打开它的 `requires`。UI case 独立注册，ID 与执行条件见 [UI runner](../../scripts/dev/verify/e2e/ui-smoke.mjs) 和 [Composer 矩阵](../../scripts/dev/verify/e2e/ui/composer-matrix.mjs)。

单跑 G2a：`./scripts/dev/verify/e2e/run.sh --ui --only ui.chat-space.g2a_shared_send`。两个独立浏览器会话在生产 `/spaces/:id` 路由验证：成员不能使用未共享的资产；共享后通过宿主目录补全创建空会话，再由 Composer 上传普通文件，首次发送携带 Temp 回执并触发一次同机 Builtin 模型 mock。移出成员后，浏览器收到失权提示且空间 API 返回 404。验证 Docker 内非安全上下文时，在与 Studio 模型请求共享回环地址的网络命名空间中运行 `ui-smoke.mjs`，将 `--base-url` 和 `--backend-url` 都指向应用的非回环 HTTP 地址，并在同一免费单用例上加 `--insecure-g2a-attachment <普通本地文件>`。该模式使用指定文件执行同一上传流程，并断言 `window.isSecureContext === false`。

默认 L1 case inventory、前置条件及契约以矩阵 `--list` / `--docs` 输出为准；`environment.bind_code_install_scripts` 检查 Environment 绑定码的签发、30 分钟有效期、替换与单次兑换，以及安装、卸载脚本的响应内容；不在目标主机执行安装。通用 API case 还检查 Harness/Canvas、附件、事件与错误响应等独立契约。`events.heartbeat_keepalive` 通过 `/ws/client` 明文 Mux `events` 流验证应用 heartbeat；Thread 事件 case 也通过同一流承载订阅、ACK、snapshot 与增量。所有 HTTP 4xx 断言必须显式给出 problem `code`；`code=conflict` 必须同时给出精确 `reason`，其他 reason 一旦断言也按完整字符串匹配，不能只检查状态码。

L1 `catalog.internal_tools_hidden` 核对 Agent 可选工具目录包含 `task`，不包含内部 `compact` 或独立插件工具。Catalog seed 与 CRUD 同时校验资源 UUID、扁平 Agent 字段及 UUID 引用。
L1 `settings.system_contract_cas` 同时比较 Composer 图片输入接口与系统设置，核对无已知模型上限时使用系统档位和数量预算，并检查必需的 mux STUN 设置 section；它不调用真实 Provider。真实图片识别属于 L2。

个人设置的 L1 契约用例 `crud.agent.archive_restore` 验证 Agent 恢复版本和共享计数，`crud.agent.lifecycle` 验证活动 Agent 删除以 `AGENT_NOT_ARCHIVED` 冲突且归档后才可硬删，`environment.card_config_cas_roundtrip` 验证 LSP server 启用状态与环境变量的 API 往返、CAS 以及活动 Environment 删除以 `ENVIRONMENT_NOT_ARCHIVED` 冲突，`environment.mcp_secret_status` 验证启用与禁用 MCP 服务器的公开设置、已配置凭据状态及 GET 不回显凭据值（两个 Environment 用例均不启动语言服务器，也不连接 MCP 服务）。Environment 与 Agent 的 E2E fixture 清理先读取权威版本、归档活动资产、再读取归档版本并硬删除；归档前置错误不被视为清理成功。以上契约以矩阵 `--list` / `--docs` 为准。

阅读 case 结果时还需保留两个边界：

- 无 READY owner 的 IDE 用例验证无 query 的视图集合读取及视图读写（含仅带实例围栏的 recover）在路由层以 `409 unavailable + DAEMON_NOT_READY` 拒绝，且不伪造视图或绑定。它不覆盖 READY 后的绑定或 `ide-data` grant 签发/续期。已提交 resume 的只读重放和跨连接恢复由 Java 三节点回环测试 `IdeThreeNodeHttpFixtureTest` 覆盖，无需真实 Daemon。
- 默认 L1 的 `session.attachment_missing_session` 和 `thread.model_request_debug_missing_thread` 分别验证无对应会话的 Blob 访问和不存在 Thread 的预览请求被拒绝。正向用例 `session.attachment_sign_and_stream` 与 `thread.model_request_debug_draft_settings` 创建真实 ChatSpace 会话，需通过 `--with-tools` 提供 READY Environment；前者另需宿主 `ffmpeg` 生成预览。默认矩阵不运行这两个正向用例。Session 附件持有、签名和流读取也由 `AttachmentOwnershipHttpIntegrationTest` 在不启用真实 Daemon 的条件下验证。
- `node --test scripts/dev/verify/e2e/tests/*.test.mjs` 只验证 case 与 HTTP mock 的脚本契约，
  不能替代对真实服务执行对应 case。

更改 API 契约、首发顺序或 usage 语义时，同步 case、fixture、生成的前端契约与本节的分类说明。L1 `thread.queued_command_batch` 先创建空 Session，再通过公开 turn API Start 一个回合；首个受控 Provider 请求保持运行时，向同一活动 `turnId` 连续 Append 两条 USER。两条 Append 返回连续 `commandSequence`，并由同一次 INPUT 快照按序收割到同一后续回合；用例核对两条消息共属一个 `TURN_START`，队列清空且 Thread 到达闭合 `TURN_END`。它还验证 Thread GET 基线、WebSocket `subscribed` ACK cursor `0`、后续初始 `snapshot`、`realtime` 提示与不依赖 HTTP 追更的连续快照，最后用 `afterEntryId` 增量核对持久化 Entry 链。Builtin 快照不返回 Local 运行时能力；Local 的正向能力和忙时分流由上表中的 A1 假 CLI 生产链测试覆盖。此用例覆盖公开 Append 批量排队，不覆盖 Runtime 内部 `acceptCommands` 批次。`thread.queued_command_batch`、`model.attempt_failure_visibility` 与 `interaction.pending_input_contract` 不调用真实 Provider；它们需要宿主 mock 和 READY Environment，单实例通过 `--with-tools` 启用，双节点 `--distributed` 不运行它们。

默认 backend URL 是 `http://127.0.0.1:18081`，frontend URL 是 `http://127.0.0.1:5173`。单实例 runner
每次启动自己管理的 Backend、Vite 和独立 Compose 依赖栈；不会复用已有 Backend/Frontend，也不会杀占用端口的进程。
端口被占用时 runner 会报错退出。需要避开冲突时可手动指定宿主端口，例如：

```bash
BACKEND_PORT=28081 FRONTEND_PORT=25173 ./scripts/dev/verify/e2e/run.sh
```

Compose 为 PostgreSQL 与 MinIO 动态分配 loopback 宿主端口；runner 查询映射后将实际端口用于连接，
不需要预留固定的数据库或 MinIO 宿主端口。退出时自动停止本次启动的 Backend/Frontend，并对本次唯一
Compose project 执行 `down --volumes --remove-orphans`，其数据库与 MinIO 卷也会删除；不要将该临时栈用于保存数据。

Backend 只连接本次 Compose 项目创建的数据库 `kk_studio_e2e_matrix` 与私有存储桶 `kk-studio-e2e-matrix`，
不使用外部数据库或 S3 endpoint。Flyway 从空数据库初始化当前 Schema 与种子；MinIO 容器通过
[`deploy/dependencies/minio-client/init-bucket.sh`](../../deploy/dependencies/minio-client/init-bucket.sh) 创建桶。即使只跑免费 L1 也会启动这两项依赖。
`--rebuild` 默认允许 Maven 在线解析依赖，只有 `E2E_MAVEN_OFFLINE=true` 时才加 `-o`。
`E2E_WORK_DIR` 默认 `runtime/e2e`；工具 case 的任务工作目录默认是其下的 `environment`（fixture
路径与 Tool 调用的 `workdir` 都由它派生，不是 Daemon 配置），可由 `DAEMON_ENV_ROOT` 覆盖。

宿主单实例在使用 `--with-tools`、`--real` 或 `--ui` 时启动 Daemon；真实模型和浏览器用例需要 READY Environment 来创建 Session，但不会因此启用额外的 Tool case。测试启动器构建本轮使用的 Daemon 可执行文件，并使用独立的 `DAEMON_CARD_HOME`（默认位于 `$E2E_WORK_DIR` 下）。若卡片尚不存在，测试启动器先通过 helper 签发一次性码，经 stdin 交给测试程序的 `daemon bind`；随后直接调用该程序的 `daemon start <UUID> --card-root <card-root>` 并等待 READY。此宿主单实例流程使用本机 E2E Studio URL；distributed/reliability 栈则在容器内创建 named-volume 卡片并通过栈内 HTTPS 绑定。

| 变量 | 默认 | 作用 |
| --- | --- | --- |
| `DAEMON_ENV_NAME` | `tool-e2e` | 矩阵的 `--daemon-env`，供 Tool case 按卡片名称匹配 |
| `DAEMON_ENVIRONMENT_ID` | `11111111-1111-1111-1111-111111111111` | 原生卡片 UUID selector |
| `DAEMON_CARD_HOME` | `$E2E_WORK_DIR/daemon-home-<stack-suffix>` | 本次 E2E 使用的隔离 HOME；可覆盖 |
| `DAEMON_ENV_ROOT` | `$E2E_WORK_DIR/environment` | Tool case 工作目录，不是卡片数据根 |

`DAEMON_ENV_NAME` 与 UUID 对应同一张已绑定卡片；否则 `daemon.ready` 与 Tool case 无法对上。CLI 的 `--card-root` 跟在 selector 后。

`--ui` 运行已注册的 Playwright UI case，包括环境管理页及需要显式开关的 Canvas/真实模型流程。[ChatSpace 契约矩阵](../../scripts/dev/verify/e2e/ui/chat-space-contracts.mjs) 中，`ui.chat-space.composer.settings_controls_batch` 验证 Builtin Model/Variant 以 `{type: 'BUILTIN', modelName, variant}` 随 Start 提交，并在实际回合与 Provider 请求中生效；忙时 Append 另行验证不携带覆盖。UI case 的实际入口、ID 与执行条件以 [`ui-smoke.mjs`](../../scripts/dev/verify/e2e/ui-smoke.mjs) 和 [`composer-matrix.mjs`](../../scripts/dev/verify/e2e/ui/composer-matrix.mjs) 为准；API 矩阵的 `--list` / `--docs` 不包含 UI inventory。运行前应以这两个入口核对 UI case 注册、执行条件和 ChatSpace/Session 请求契约。

### 真实 Provider 与付费边界

隔离的付费验收可给 `run.sh` 添加 `--results-only`。它不启用付费能力，也不改变 case 选择或退出状态。
同步器用隔离栈的管理员会话更新 Provider，不跟随重定向。API 与 UI 报告（含 `latest`）只记录结果，不包含回包、异常正文、堆栈、日志或截图；凭据同步和就绪探测不回显响应。
本次启动的 Studio 使用无 appender 的测试 Logback 配置，Studio、Vite 与 Daemon 的进程输出不写日志文件。
未启用该参数时，免费和普通真实运行保留原有诊断。

只在本地临时栈中使用，并单独指定本次的 `E2E_WORK_DIR` 与 `E2E_REPORT_ROOT`，不要与其他运行共享。
该模式约束 runner 的输出，不清除旧诊断，不阻止 Studio 在临时数据库或对象存储中处理和保留业务数据，
也不保护外部 Provider、代理、浏览器临时数据或工具自己的存储。不要给验收进程附加外部录制或调试设施。

E2E 矩阵只有真实模式会读取并同步宿主凭据。单独使用 `--real` 时默认要求并同步全部四组完整 pair；`--real-model <idSuffix>` 则只要求、同步并检查所选模型对应的 pair，缺失或只给一半都会在启动前失败。四组变量为：

- `TEST_GOOGLE_BASE_URL` + `TEST_GOOGLE_API_KEY`
- `TEST_OPENAI_RESPONSES_BASE_URL` + `TEST_OPENAI_RESPONSES_API_KEY`
- `TEST_ANTHROPIC_BASE_URL` + `TEST_ANTHROPIC_API_KEY`
- `TEST_OPENAI_BASE_URL` + `TEST_OPENAI_API_KEY`

`--real-model` 取值为 [real-models](../../scripts/dev/verify/e2e/lib/real-models.mjs) 声明的 `idSuffix`：
`google_gemini`、`openai_responses`、`minimax_anthropic`、`deepseek_chat`。
运行时变量名以 `node scripts/dev/verify/e2e/sync-provider-credentials.mjs --list-env` 的输出为准；
追加 `--real-model ID` 可只列出所选模型需要的变量名。

变量按协议区分：`TEST_OPENAI_RESPONSES_*` 写入 `openai` Responses Provider，
`TEST_OPENAI_*` 写入 `deepseek` Chat Completions Provider；Provider 名称与模型身份不变。
使用同一个 CPA 网关时，先设置不含版本路径的 `CPA_BASE_URL` 和 `CPA_API_KEY`，再导出：

```bash
export TEST_GOOGLE_BASE_URL="${CPA_BASE_URL%/}/v1beta"
export TEST_GOOGLE_API_KEY="$CPA_API_KEY"
export TEST_OPENAI_RESPONSES_BASE_URL="${CPA_BASE_URL%/}/v1"
export TEST_OPENAI_RESPONSES_API_KEY="$CPA_API_KEY"
export TEST_ANTHROPIC_BASE_URL="${CPA_BASE_URL%/}"
export TEST_ANTHROPIC_API_KEY="$CPA_API_KEY"
export TEST_OPENAI_BASE_URL="${CPA_BASE_URL%/}/v1"
export TEST_OPENAI_API_KEY="$CPA_API_KEY"
```

Runner 只读取导出的 `TEST_*`，不直接读取 `CPA_*`。

对应模型固定为 `google/gemini-3.8-flash`、`openai/gpt-6-luna`、
`minimax-anthropic/MiniMax-M3` 和 `deepseek/deepseek-v4.1-flash`；这些是 Provider 与 wire modelId
的固定组合，逻辑模型名以 seed 定义为准，不会静默改 provider 或 modelId。OpenAI Responses
的 E2E 代理模型 GPT-6 Luna 使用原生 `xhigh` 和 `max` 推理等级，与 `off`、`low`、`medium`、
`high` 一起由 `real.reasoning_levels.*` 验收。OpenAI 与 DeepSeek 的 Base URL 会去掉尾部斜杠
并补齐 `/v1`；Gemini 与 MiniMax Anthropic 只去尾部斜杠。

同步通过 backend API 写入 E2E database 中对应的 seed Provider row，credential 不进入 seed
SQL/resource、Compose、Dockerfile、image layer、backend/Daemon environment 或报告。不要把
`docker inspect`、完整 endpoint 或数据库凭据内容放进报告。未开启真实模式时，runner 会在首个 case
前对整个 Provider catalog 做 fail-closed 检查：任何 configured row 或非空 `baseUrl` 都会阻止免费
矩阵运行，因此复用曾执行真实 E2E 的 database 会失败，需要改用全新未配置的 E2E database。

真实 Agent 可靠性矩阵使用独立的 `TEST_MINIMAX_BASE_URL` + `TEST_MINIMAX_API_KEY`，只更新其隔离
database 中的 `minimax` Responses Provider。该 pair 与 E2E 四组凭据同处
`sync-provider-credentials.mjs` 的统一清单，运行时从已导出的环境变量读取。

`real.image_input.*` 覆盖 seed 声明支持图片的 Gemini、OpenAI Responses 与 MiniMax Anthropic，
需同时启用 `real` 和 `canvas-storage`。每例上传纯红 PNG，以 `USER_MESSAGE` 附件发给模型，
要求用一个英文单词回答颜色，校验回复含 `red`、没有 `ASSISTANT_ERROR` 且用量七字段完整。
`real-image-input-*.json` 仅记录模型、变体、颜色是否匹配和用量，不包含原始图片或回复。
具体用例 ID 和契约以 `--list` / `--docs` 为准。

四种协议的文本缓存验收已注册为 `real.text_cache.*`，可由矩阵自动执行，不需要另加手工探针。
取得付费授权并提供目标凭据后，必须使用隔离的新 DB、S3 与后端，不复用开发或生产环境。
只跑一个模型的缓存用例，可同时指定模型和用例：

```bash
./scripts/dev/verify/e2e/run.sh --real-model deepseek_chat --only real.text_cache.deepseek_chat
./scripts/dev/verify/e2e/run.sh --real-model google_gemini --only real.text_cache.google_gemini
```

Google 固定首轮加 1 个 follow-up（最多 2 次），其他协议首轮加最多 3 个 follow-up（最多 4 次，
命中即停）；case 不自动加重试。每轮验证 marker、usage 七字段及厂商代数，同时要求 IDLE、
无 active `modelInvocation`、无 `queuedCommands`，对应 `TURN_END` 为 COMPLETED 且
`continueModel=false`。非 Google 必须至少一个 follow-up 的 `cacheReadTokens>0`。
Gemini implicit cache 是机会性能力，零缓存不会导致失败：**Gemini PASS 只代表协议执行与 usage
通过，不代表缓存命中**。

报告中的 `real-text-cache-*.json` 使用统一 `rounds`，每轮 `ordinal` 从首轮 1 开始，记录 usage
七字段及单请求 `cacheReadRatio=cacheReadTokens/(inputTokens+cacheReadTokens+cacheWriteTokens)`。
`modelRequestCount` 是已完成观测数，不是底层 transport retries 计数；`cachePolicy` 为 Google
`observed`、其他 `required`，`cacheOutcome` 按 follow-up 观测记录 `HIT` / `NOT_OBSERVED`，
尚无后续观测时为 `NOT_EVALUATED`。它与 case PASS/FAIL 独立。每轮成功观测立即写入白名单 artifact，
强缓存断言前已落盘；失败也保留此前完成轮次的数值，不输出原始 provider 配置、URL、错误或模型回复。

独立的 [`AnthropicHistoryCacheLiveProbeTest`](../../harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/impl/anthropic/AnthropicHistoryCacheLiveProbeTest.java)
用于测量历史断点，而非仅验证 system 前缀命中。它直接调用 Provider，不启动应用或数据库；默认只执行免费 wire 形状检查。
已授权付费、且 `TEST_ANTHROPIC_BASE_URL` / `TEST_ANTHROPIC_API_KEY` 完整时，可显式运行：

```bash
env JAVA_HOME="$JAVA_HOME_21" KK_STUDIO_REAL_CACHE_PROBE=true \
  mvn -pl harness/model -am -Dtest=AnthropicHistoryCacheLiveProbeTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

该探针固定使用 `minimax-anthropic/MiniMax-M3` 的 wire model `claude-fable-5-dd-3M-xaMiniM`，
关闭推理，每次输出上限 128 token，总共最多 4 次请求、不重试。两个独立 nonce 会话各先预热约 7k token
的用户历史，再增加 24 个文本块；一组保留历史端点，另一组只删除历史标记、保留末端。
system 很短，两组都保留其固定的 ephemeral 标记。
输出只包含标记位置、状态和数值 usage。上游可能自动缓存或不报告缓存写入，因此成功完成测量不等于证明断点带来提升；
应比较两组读缓存 token，并明确该结果只适用于凭据指向的线路，不等同于 Anthropic 官方服务行为。

`--real-model` 收窄文本、推理和图片专项，并让 stop、branch、真实 UI 与两个内建工具用例使用同一个模型。
用例的能力门槛不变。未知或重复的 `--real-model`，以及与 `E2E_BUILTIN_MODEL` 冲突的选择，都会在启动前失败。

不指定 `--real-model` 时，真实模式仍覆盖四个 Provider 的专项，stop、branch 和真实 UI 默认使用 MiniMax。
`E2E_BUILTIN_MODEL` 仍可独立指定 `real.task_delegation` 与 `tool.read_turn` 的模型（默认 `minimax_anthropic`）；
不影响其他用例，非法值在工具用例选模时失败。工具用例将实际模型写入 case artifact。
`tool.read_turn` 从观测到 `WAITING_APPROVAL` 的 Thread 快照读取 `activeTurnId`，用作审批请求的
`turnId`，并用同一个 `turnId` 和 `decisionId` 验证审批重放。

Seedance prepare-only smoke 不走 E2E 隔离栈，会访问真实 OpenCLI Hub。需要验证页面准备与 checkpoint 时，按 [deploy/test 的完整命令](../../deploy/test/README.md#真实-seedance-prepare-only-边界)显式确认。该入口固定 `seedance2.0fast`、`ratio=16:9`、`duration=4`、`submit=0`、`retry=0`，不点击生成、不创建 FunctionRun，也不下载或导入视频。正式 Seedance/GPT Image 提交可能产生费用，须由人工通过应用的独立真实提交开关启用。

### 分布式双节点栈

`--distributed` 启停 [deploy/distributed](../../deploy/distributed/compose.yaml) 的双 App/三 Daemon
栈（临时 CA、独立 TLS ingress 与 named volumes），并在适用 case 上启用 L5；它完全免费，不读取宿主真实 Provider 凭据，也不改变默认单实例路径。需要检查的 L5 用例由 `--only` 选择；case 描述定义检查目标，不代表已通过或已完成故障重试。栈的手工命令、端口、TLS、故障注入与清理语义见
[部署与运行](deployment.md#deploydistributed双节点零-app-to-app-网络栈)。

## 可靠性

### 确定性回归

```bash
./scripts/dev/verify/reliability/regression.sh --help
./scripts/dev/verify/reliability/regression.sh --iterations 1
./scripts/dev/verify/reliability/regression.sh --iterations 3 --report-root reports/reliability
```

`--iterations` 取值 `1..100`（默认 `3`），首轮失败即停止后续轮次。runner 不启动
backend/frontend/daemon/Compose，只从仓库根目录用 JDK 21 运行冻结的 Java/Surefire 集合；
测试本身会按各自基座启动隔离 PostgreSQL Testcontainers，仍需 Docker，不操作部署数据库；
每轮开始还会删除目标模块原有 Surefire 报告目录，当前结果复制到本次报告目录。
`TARGET_MODULES` 与 `TARGET_FQCNS` 是该集合的唯一精确 inventory，覆盖 Web event/transport、
Canvas Function Work/dispatcher、Harness Work/notification 和 Platform Storage cleanup。每轮要求
目标模块的 Surefire XML 证明 `tests > 0`、`failures = 0`、`errors = 0` 且不是全 skipped；
缺失目标类或不符合 testsuite 身份/计数约束的报告、Maven `[ERROR]`、
`Surefire is going to kill` 或非零退出都失败。
XML 检查不是通用语法验证器，不能把这道门禁称为任意畸形 XML 的完整校验。

### 隔离栈与真实 Agent 矩阵

栈的 `up`/`status`/`logs`/`inspect`/`down` 生命周期与端口见
[部署与运行](deployment.md#deployreliabilityapp--environment-daemon)。运行前安装 browser relay bundle 所需链接依赖并准备 JDK 21 TLS 工具：

```bash
npm --prefix frontend ci
export JAVA_HOME=/usr/local/opt/jdk21
```

`up` 默认不使用 Provider；只有显式传入 `--sync-minimax` 且提供宿主 `TEST_MINIMAX_*` 时才同步凭据。它在栈内生成临时 CA/TLS，通过 stdin 将 binding code 交给真实 `kk-cli daemon bind`，并把卡片与工作区写入 named volume；不需要预置 card-root 或 HTTPS 服务。`tls-ca` 用于查看本次运行的临时 CA；`down --volumes` 会删除 Compose 数据卷和临时 TLS 文件。工具隔离由 `inspect` 断言。矩阵专用的准备命令是：

```bash
./scripts/dev/verify/reliability/stack.sh snapshot
./scripts/dev/verify/reliability/stack.sh case-reset '<case-id>' pi
./scripts/dev/verify/reliability/stack.sh case-deps '<case-id>'
./scripts/dev/verify/reliability/stack.sh tool-smoke
```

先把 `<case-id>` 替换为 inventory 中的实际值；`case-reset` 最后一项可选 `pi` 或 `pi-base`。
`snapshot` 不猜测宿主目录，`PI_ANCHOR` 和 `PI_BASE_ANCHOR` 都必须显式指向 clean Git worktree。
`kk-cli` 是该栈唯一的 Daemon 可执行文件，服务入口使用卡片选择式 `kk-cli daemon start <name|uuid>`。Environment 卡片在 named volume 内创建；binding code 只经 stdin 传给 CLI，不输出 REST 内容或 code。

真实 Agent runner 只在显式执行时调用 Provider：

```bash
node scripts/dev/verify/reliability/run-agent-matrix.mjs --help
node scripts/dev/verify/reliability/run-agent-matrix.mjs --list
node scripts/dev/verify/reliability/run-agent-matrix.mjs --only CASE_ID
node scripts/dev/verify/reliability/reassess-agent-run.mjs '<runId>'
```

| Flag | 默认/语义 |
| --- | --- |
| `--list` | 列出冻结矩阵，不做 HTTP/model call |
| `--only CASE_ID` | 可重复选择 case |
| `--base-url URL` | `http://127.0.0.1:18091` |
| `--daemon-env NAME` | `docker-reliability` |
| `--report-root DIR` | `reports/reliability` |
| `--max-cost-usd N` | 默认 `5`，取值 `0..5`，硬上限为 USD 5 |

case 集合、模型/变体组合与 tool policy 由 [scripts/dev/verify/reliability/matrix.mjs](../../scripts/dev/verify/reliability/matrix.mjs)
和 [policy.mjs](../../scripts/dev/verify/reliability/policy.mjs) 定义。真实执行前 runner 要求 provider、
model、variant、Tool catalog 和 Environment `READY` 全部匹配；未知 cost、超过上限、测试或工作区
隔离证据缺失都 fail closed。`--real`/`--with-tools` 等 flag 只属于
[`scripts/dev/verify/e2e/run.sh`](../../scripts/dev/verify/e2e/run.sh)，不适用于该 runner。

## 性能基线

```bash
./scripts/dev/verify/performance/run.sh --help
./scripts/dev/verify/performance/run.sh
./scripts/dev/verify/performance/run.sh --duration-seconds 5
./scripts/dev/verify/performance/run.sh --skip-build
./scripts/dev/verify/performance/run.sh --report-root /tmp/kk-studio-performance
```

| Flag | 当前值 |
| --- | --- |
| `--duration-seconds N` | `1..120`，默认 `10`；每场景先 warmup `1s` |
| `--report-root DIR` | 默认 `reports/performance`；拒绝 root、仓库根、非目录和 symlink |
| `--skip-build` | 复用 `kk-studio-app:performance-baseline` |

runner 使用 Node 内置 `fetch`，单请求超时 `5000ms`。隔离栈就绪后，用预置 Studio 测试账号登录，
后续 API 请求只向同源发送会话 Cookie，不跟随重定向。运行使用
[deploy/test](../../deploy/test/README.md) 的离线 mock 和默认宿主端口，不读取真实凭证、不启动 Daemon。

运行开始与退出都无确认提示地执行同名测试栈的 `down --volumes --remove-orphans`，
删除 PostgreSQL/MinIO 数据；`--skip-build` 只跳过镜像构建，不取消这项副作用。
执行前确认 `kk-studio-canvas-test` project 没有需要保留的数据。

| 场景 | 并发 | 请求 | error | p95 | throughput RPS | 最少样本 |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| `health` | 16 | `GET /actuator/health`，验证 `status=UP` | 0 | `<=250ms` | `>=50` | 20 |
| `catalog` | 16 | 带会话 Cookie 请求 `GET /api/platform/models`，验证目录列表（隔离栈未预置模型时为空） | 0 | `<=500ms` | `>=25` | 20 |
| `canvas` | 4 | 空间内创建 Canvas，验证接受回执包含资源标识和目录版本 | 0 | `<=1500ms` | `>=5` | 20 |

Canvas 场景用独立空间、根目录及初始树版本作为测试数据。预热和测量使用同一批空间；
每个 worker 串行创建画布，每次写入使用新的幂等键，下一次请求的 `expectedTreeVersion` 取自上次回执。

阈值与响应校验由 [`runner.mjs`](../../scripts/dev/verify/performance/runner.mjs) 定义。
这是本机免费回归基线，不是容量规划；以本次 `reports/performance/latest/report.md` 的样本、
错误、延迟与吞吐判断是否通过，字段契约失败应先按正确性问题处理。

百分位是 nearest-rank，按 `ceil(p / 100 × n)` 取值；错误请求仍计入延迟，少于 20 个测量样本
fail closed。空间以及 Canvas 预热和测量期间创建的行会保留，超时或中断的请求也可能已创建行；
runner 不通过 HTTP 清理，直到隔离测试数据库/volume 清理时才消失。正常、失败、超时、INT、
TERM 时脚本执行 `down --volumes --remove-orphans`。只创建不删除的事务不能与包含删除的
create+delete 工作负载结果比较。

## 供应链门禁

```bash
./scripts/dev/verify/supply-chain/run.sh sbom
./scripts/dev/verify/supply-chain/run.sh audit
./scripts/dev/verify/supply-chain/run.sh image
./scripts/dev/verify/supply-chain/run.sh all
./scripts/dev/verify/supply-chain/run.sh test
./scripts/dev/verify/supply-chain/run.sh help
```

| 子命令 | 内容 |
| --- | --- |
| `sbom` | backend/frontend CycloneDX JSON SBOM，校验文件非空可解析 |
| `audit` | frontend `npm audit` + Maven OWASP Dependency-Check |
| `image` | 构建 App/Daemon，运行功能 smoke，再用 pinned Trivy 扫描 |
| `all` | `sbom`、`audit`、`image` 的合取结果 |
| `test` | [supply-chain.test.mjs](../../scripts/dev/verify/supply-chain/tests/supply-chain.test.mjs)，不联网 |

根 POM 的 `supply-chain` profile 是显式 profile：CycloneDX Maven Plugin `2.9.3` 生成 JSON schema
`1.6` 的非 test-scope aggregate BOM；OWASP Dependency-Check `13.0.0` 输出 HTML/JSON/SARIF，
`failBuildOnCVSS=0`、`failOnError=true`、关闭 OSS Index、启用 NVD update。

Boot 保持 `4.0.8`，Servlet 容器与 Netty 仍在受支持的 Jetty 12.1.x / Servlet 6.1、
Netty 4.2.x 平台上。安全修订统一由根 POM 的 `dependencyManagement` 管理，模块不得另行覆盖；
Netty、Jackson 2/3 与 Kotlin BOM 在 Boot BOM 前导入，以 Maven 首次声明优先规则生效。
`run.sh test` 的声明守卫、
[ResolvedSecurityDependenciesTest](../../web/src/test/java/fun/fengwk/kkstudio/web/ResolvedSecurityDependenciesTest.java)
的真实 classpath 版本回归与
[BootPlatformCompatibilityIntegrationTest](../../web/src/test/java/fun/fengwk/kkstudio/web/BootPlatformCompatibilityIntegrationTest.java)
的真实启动断言共同守住该边界。Kotlin BOM 统一运行时版本；现代 stdlib 已包含 common metadata，
根 POM 的 OkHttp 管理项限定排除传递的 `kotlin-stdlib-common` JAR，不增加额外依赖。

- `NVD_API_KEY` 可选。有 key 时脚本在临时目录创建 mode `600` 的 `settings.xml`（server id
  `kk-studio-supply-chain-nvd`），Maven 进程不继承 key，key 不进入 command line、POM、summary 或
  log；无 key 时使用 NVD 官方 JSON 2.0 feed。
- 在线源、Maven Central、npm registry、NVD 或 report generation 不可用时保持 `FAIL`；缺失数据
  不能生成 `PASS`。策略是零 suppression 与零漏洞，Dependency-Check 与 npm audit 都不配置白名单。
- Trivy image 固定为脚本中的 immutable digest，并校验版本 `0.74.0`；扫描过滤 `HIGH,CRITICAL`
  且包含无修复版本的条目，不使用 suppression 或 `--ignore-unfixed`。cache volume 默认 `kk-studio-trivy-cache`，可用
  `SUPPLY_CHAIN_TRIVY_CACHE_VOLUME` 覆盖；已有完整 cache 时设置 `TRIVY_SKIP_DB_UPDATE=true`，
  cache 不完整仍失败。
- `SUPPLY_CHAIN_TRIVY_NETWORK` 可显式指定 Docker network 名称或 ID（字母/数字开头，后续仅允许
  字母、数字、`_`、`.`、`-`），例如 `SUPPLY_CHAIN_TRIVY_NETWORK=host ./scripts/dev/verify/supply-chain/run.sh image`。
  空值保持自动行为：loopback proxy 使用 host，其他情况使用 Docker 默认网络；该选项仅影响 Trivy，
  不修改 DNS、不依赖特定机器 hostname，代理值不进入 scanner argv。
- Trivy 非零、JSON 缺失或不可解析、二次解析发现任一 HIGH/CRITICAL、镜像 smoke 失败或默认 user
  为 root，都保持 `FAIL`。

`image` 构建的镜像与可覆盖 tag：

| 镜像 | Dockerfile | 默认 tag | 覆盖变量 |
| --- | --- | --- | --- |
| App | [`deploy/local/Dockerfile`](../../deploy/local/Dockerfile) | `kk-studio-app:supply-chain` | `SUPPLY_CHAIN_APP_IMAGE` |
| Daemon | [`deploy/reliability/daemon.Dockerfile`](../../deploy/reliability/daemon.Dockerfile) | `kk-cli:supply-chain` | `SUPPLY_CHAIN_DAEMON_IMAGE` |

App 镜像 smoke 在默认 non-root user 下检查 Java、`ffmpeg`、`ffprobe`、`kk-studio-heif-probe` 与 `curl`。Daemon 的多平台编译、单元测试与 IDE 扩展测试见 [`daemon/README.md`](../../daemon/README.md) 和上方定向检查表。Daemon 发布归档、容器镜像与供应链 gate 由发布流程维护；其镜像资产和扫描报告不能替代当前 Go 源码树中的测试结果。


## 本机 preview 与共享数据面联调

该拓扑要求远端部署以受控 `prod` App（例如 `kk-studio-app`）承担共享
数据库唯一的 Flyway owner 与 Harness worker；本仓脚本不校验外部容器数量。镜像、挂载与变量契约见
[部署与运行](deployment.md#外部-compose-与共享数据面拓扑)。

| 面 | 位置 |
| --- | --- |
| 异步 Work（Thread/Model/Tool processor，含 Tool 执行） | 仅远端 `kk-studio-app` 的 worker |
| 本机 preview 的 Vite/HMR、同步 HTTP API、查询投影、应用事件 WebSocket | 开发机上的 Backend 与 Vite |
| Environment 的宿主能力 | 开发机（或其它目标主机）上的 Environment Daemon |

在本机 preview 提交命令时，同步 HTTP 处理使用当前工作区代码，随后产生的异步 Harness Work
使用远端正在运行的镜像，同一用户流程明确允许跨两个版本边界；共享 PostgreSQL/S3 是唯一数据
事实源。两个版本的 schema、持久 JSON 与 Work wire 兼容时可继续联调；
schema、持久 JSON 或 Work wire 确实不兼容时，停止 preview 写入并评估已授权的部署切换；
只有无法沿用现有 schema 且数据所有者批准重建时才按下文处理数据库，健康 S3 默认继续复用。
修改 processor/runtime 等异步执行路径不会在本机 preview 中
生效，这些改动在远端镜像更新前只能由自动化测试验证，本机 preview 只覆盖前端、同步 API 和查询
行为。

### 本机 preview 的外部数据面

[scripts/dev/shared-preview.sh](../../scripts/dev/shared-preview.sh) 是开发机上的一条命令入口：它连接远端部署已有的
PostgreSQL/S3 启动已打包的 Backend 与 Vite/HMR，并复用
[scripts/dev/app.sh](../../scripts/dev/app.sh) 的全部子命令。

```bash
./scripts/dev/shared-preview.sh start
./scripts/dev/shared-preview.sh status
./scripts/dev/shared-preview.sh logs all
./scripts/dev/shared-preview.sh stop
```

配置默认来自 `$HOME/.config/kk-studio/shared-preview.env`，只有 `SHARED_PREVIEW_ENV_FILE` 能改成别的路径；模板是
[scripts/dev/shared-preview.env.example](../../scripts/dev/shared-preview.env.example)，只含键名与空值，真实
值永远留在仓库之外。文件必须是当前用户所有的绝对路径普通文件、不是符号链接、没有 group/other
权限位：

```bash
install -d -m 700 ~/.config/kk-studio
install -m 600 scripts/dev/shared-preview.env.example ~/.config/kk-studio/shared-preview.env
```

只在首次配置时复制模板；`install` 会覆盖同名配置文件，不要用它重置已有凭据。随后在仓库之外填入真实值。

[scripts/dev/app.sh](../../scripts/dev/app.sh) 只按 `KEY=VALUE` 逐行字面量解析，不使用 `source`/`eval`，
只按第一个 `=` 拆分，忽略空行与 `#` 注释行；键必须落在外部数据面的白名单内，值不缺失、不出现在
日志或命令参数里。任何失败（相对路径、目录、符号链接、属主不符、权限过宽、未知键、缺值）都在
启动任何服务之前报错，且不会回显文件内容。

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `BACKEND_HOST` / `BACKEND_PORT` | `127.0.0.1` / `18080` | 本机 Backend 监听地址与端口 |
| `FRONTEND_HOST` / `FRONTEND_PORT` | `127.0.0.1` / `5173` | 本机 Vite/HMR 监听地址与端口 |
| `SHARED_PREVIEW_ENV_FILE` | `$HOME/.config/kk-studio/shared-preview.env` | 外部数据面配置文件的绝对路径 |
| `DEV_WORK_DIR` | `runtime/dev` | log 与 PID 目录 |

入口固定 `SPRING_PROFILES_ACTIVE=prod`、`SPRING_FLYWAY_ENABLED=false` 和
`KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false`：即使调用方或环境里有相反取值也以这组为准，
缺配置或不一致时在启动前失败。`SPRING_PROFILES_ACTIVE` 不是 `prod`、Flyway 没有关闭、或进程
试图承担 Harness worker，都会直接报错，不会让本机进程成为第二个迁移执行者或第二个 worker。

要让预览环境使用宿主工具，从该 Studio 的 Environment 卡片复制安装命令并在目标主机运行，再确认「已连接」。安装器绑定当前 Studio origin 并启动受管服务；Daemon 只连接该 origin 的 `/ws/daemon?environmentId=<UUID>`，query 中的环境 ID 仅作只读路由提示。若 Studio 地址变更，按[更换 Studio 地址](environment-daemon.md#重装与更换-studio-地址)重新安装。

### 共享数据库重建

配置保存在产品中，数据库维护只负责备份与建立空库：

```text
设置 -> 同步 -> 导出 YAML
  -> 停止写入 -> 备份并重建数据库
  -> 初始化当前 Schema -> 启动产品 -> 同步 -> 导入 YAML
```

这不是运行数据迁移。健康且与镜像兼容的数据面继续复用；
只有数据所有者批准数据范围、停机窗口与恢复方案时才执行重建。
恢复入口与对象存储保护要求见[恢复与重建](deployment.md#恢复与重建)。

#### 配置导入与导出

个人配置同步使用当前用户 API `GET /api/me/config-sync`、`POST /api/me/config-sync/export`、
`POST /api/me/config-sync/check-import` 与 `POST /api/me/config-sync/import`。Sync 页面供普通用户处理本人资产；
管理员系统设置不包含在个人文件中。

个人 YAML 顶层必须带 `format: kk-studio-user-config-v1`，只接受五种资产集合：`providers`、`models`、
`agents`、`environments`、`plugins`。导出可选择条目，服务端按依赖引用方向补齐 Provider→Model→Agent→Plugin
及 Agent→Subagent，不加入无关配置；执行只写文件选择与闭包中可导入的条目。

条目按业务名称寻址，不导出数据库 UUID、版本或运行态。Provider 只导出非秘密连接与超时配置，凭据既不进入文件也不会被清除；
预检的 `credentialsRequired` 指出需要在目标实例另行设置凭据的引用。Model 与 Model Group 保留其可编辑配置。
Agent 使用扁平 `driver`：Builtin 形状为 `name`、`driver: builtin`、`defaultModelName`、可选 `variant`、
`systemPrompt`、`tools`、`skills`、`subagents`；local 形状为 `driver: local` 与 `runtime`、`model`、`effort`、
`nativeAgent`、`launchArgs`。Environment 条目携带 `name`、可选 `note` 与完整普通 `daemonConfig`，不携带卡片 UUID、
注册令牌摘要、连接身份或 MCP server 的 `env`、`headers`。缺少或无效 `daemonConfig` 会硬拒绝；省略 `note` 表示清空备注。
Plugin 条目只含 `pluginId` 和普通值文本；Plugin Secret、认证信息、受保护身份及 schema 缺省值不导出。

导入检查不写数据库，按 `created`、`conflicts`、`skipped`、`credentialsRequired` 返回引用与原因，不显示配置值。
相同名称始终是冲突，不依据内容是否变化；未知条目字段或缺失依赖可以列为跳过项。格式标记、根类别、结构、类型、有效值、必填字段或 Environment 配置错误会拒绝整份文件，未知顶层类别不作为可跳过项。
有任何冲突时，导入请求必须同时提交 `keepExisting: true` 与 `confirmedConflicts`，其引用必须与本次预检的全部冲突完全一致；已确认冲突保留目标现有内容，不会被覆盖。
有跳过项时另须显式 `allowPartial: true`，否则不写入；部分导入只写可导入条目。预览不冻结目标状态，执行时会重新校验；
导入事务失败整体回滚，既不删除文件外资产，也不覆盖现有冲突。

管理员系统设置通过独立接口 `POST /api/platform/config-sync/system-settings/export` 与
`POST /api/platform/config-sync/system-settings/import` 同步，YAML 标记为 `kk-studio-system-settings-v1`。
它要求完整的当前系统设置，不是个人资产选择；导出不包含服务端维护的 `backendNetwork.allowedPrivateDestinations`，
导入保留目标实例当前 allowlist。系统设置文档不含服务端 `mux_static_key`。

Provider 目的地址在个人导入预检中执行 outbound preflight；启用的 ComfyUI/OpenCLI 配置也在预检和应用时检查目的地，并在配置保存/实例装配时复验。OpenCLI 连接检查同样执行目的地校验。出站地址按共享策略检查全部 DNS 答案并固定连接到同一次解析的已校验 IP；管理员可在系统设置 `backendNetwork.allowedPrivateDestinations` 配置精确主机名或 CIDR 放行。所有相关请求均不自动跟随重定向；如有重定向目标，只检查其策略，不发起连接或转发凭据。ComfyUI/OpenCLI/Mavis API 直连；Media staging 的 GET 与预签名 Storage PUT 可直连或使用 IP 固定的 HTTP CONNECT 隧道，私网 Storage 也须获准。Media 插件的 `image.crop` 是本地处理，不发起 HTTP 请求。

所有同步 API 响应禁止缓存，请求体与 YAML 不写入日志。配置 YAML 不保存 Workspace、成员分配、定时任务、Session、Thread、
Canvas、执行历史、Blob 引用、连接租约或部署级数据库/S3 参数。需要完整恢复时使用全库备份及匹配的对象存储备份，而不是配置 YAML。

数据库脚本只有 [scripts/ops/reset-database.sh](../../scripts/ops/reset-database.sh)：
默认备份当前库、重命名冻结，并以原元数据创建同名空库；验收后可显式清理冻结快照。
它只连接 PostgreSQL，不管理应用或容器，也不执行 Flyway；重建目标库或删除快照时，
发现该库仍有其他会话就拒绝，不终止会话。

#### 连接

最直接的配置方式是导出以下变量：

```bash
export VPS_POSTGRES_HOST=
export VPS_POSTGRES_PORT=
export VPS_POSTGRES_USERNAME=
export VPS_POSTGRES_PASSWORD=
export VPS_POSTGRES_DATABASE=
```

也可以直接传入非敏感连接项：

```bash
./scripts/ops/reset-database.sh \
  --host <host> \
  --port <port> \
  --username <username> \
  --database <database> \
  --dry-run
```

连接项的优先级为：

```text
命令行参数 > VPS_POSTGRES_* > 标准 libpq 配置
```

标准 libpq 的 `PGHOST`、`PGPORT`、`PGUSER`、`PGDATABASE`、`PGPASSFILE`、`PGSERVICE` 和 TLS
参数仍可单独使用。只要提供了任一 CLI/VPS 非密码连接项，脚本就使用直接连接模式，不与
`PGSERVICE` 混合；未覆盖的字段仍可从对应 `PG*` 变量继承。CLI 或 VPS 显式提供 host 时还会清除
`PGHOSTADDR`，保证实际 socket 目标与所选 host 一致；纯 libpq 模式则保留 `PGHOSTADDR`。

密码没有命令行参数，只能来自 `VPS_POSTGRES_PASSWORD` 或标准 libpq 的
`PGPASSWORD`/`PGPASSFILE`。所有客户端均使用 `--no-password`，缺少凭据时直接失败，不弹出交互式
提示。目标库必须是普通 PostgreSQL 标识符，URI 和 conninfo 字符串会被拒绝。

部署基线是 PostgreSQL 17；`pg_dump` 不得比服务端旧。`reset-database.sh` 使用 PostgreSQL 15+
的 `createdb --locale-provider`，并通过 `KK_STUDIO_MAINTENANCE_DB` 选择维护库（默认 `postgres`）。
托管服务若禁止 `CREATE DATABASE` 或 `ALTER DATABASE ... RENAME`，使用服务商提供的数据库
生命周期能力；配置同步仍通过产品完成。

#### 执行

1. 在产品中导出需要保留的配置并确认文件可用；导出后停止配置编辑。
   批准维护窗口后停止全部 App/Worker、preview 与 Daemon，等待在途调用收敛，
   保持数据库重建和验收期间停写。

2. 确认仓库外备份位置、访问权限、空间与恢复能力，预检后备份并建立空库：

```bash
./scripts/ops/reset-database.sh --dry-run
./scripts/ops/reset-database.sh
```

reset 在任何改库操作前检查权限、目标库状态和其他会话；发现其他会话时直接拒绝，不主动终止，
也不代替调用者停止应用写入。调用者必须在整个 reset 期间保持目标库停写，同一目标一次只运行一个维护操作。preflight 会再次确认
当时没有其他会话，但一次会话计数不是后续写入的屏障。

真实执行在 preflight 后要求输入目标数据库名确认；无可读输入或名称不匹配就失败，
不会写备份或改库。`--dry-run` 不进入确认或改库流程。
`--yes` 可以跳过输入闸门，但只用于已有明确授权的非交互自动化，不能代替数据所有者批准。

确认后写入并验证 custom-format `pg_dump`。这份备份是 dump 开始时的一致时间点，不保证包含
dump 之后、冻结之前提交的写入。冻结后的 `<db>_pre_<UTCstamp>` 才保留 reset 完成前的最新数据。
备份在目标目录的独立临时目录中生成，经 `pg_restore --list` 和 SHA-256 校验后才发布。备份文件和校验文件都不覆盖同名产物；备份目录所在的文件系统必须支持硬链接。格式和摘要检查不代替隔离恢复演练。
空库保持原 owner/encoding/locale/tablespace/connection limit。
目标空库就位前失败时，脚本尝试清理不完整空库、解冻并恢复原库名；恢复失败会报告人工处理步骤。
备份暂存目录清理失败时，脚本会报告残留路径并以非零状态退出；若已有失败，保留原退出码。
已发布的备份及校验文件保留，已完成的数据库切换仍然生效。请按提示检查并清理暂存目录，
不要仅因清理报错而重跑 reset。空库已就位后的初始化、回灌或验收失败也不会自动回退。默认备份目录为
`${XDG_STATE_HOME:-$HOME/.local/state}/kk-studio/maintenance/backup`。

3. 通过部署侧既有的 schema/Flyway 初始化路径在空库上应用当前
[`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql)。这一步不属于维护
脚本。随后仅向维护人员开放产品入口，Worker 保持停止。

4. 在目标环境通过“设置 → 同步”[预检并导入 YAML](#配置导入与导出)。导入后检查条目结果、
   Backend 代理、各 Environment 的 `daemonConfig.proxyUrl` 和 Plugin 认证，再恢复 Worker、Daemon 和对外访问。

5. 检查 App 健康、配置、Daemon 重连、关键业务和既有 bucket。
   验收结束前保留完整备份、冻结库和对象存储数据；失败时保持停写，按部署恢复流程决定回退。

维护脚本的自动化入口是 `node --test scripts/ops/tests/*.test.mjs`，验证备份、
重建回滚、快照清理范围与确认、元数据保留、连接保护、owner-only 产物与敏感值不外泄。集成测试使用一次性 PostgreSQL 容器；
Docker 不可用时跳过的结果不能当作数据库流程通过。

#### 权限、产物与清理

- **重置权限**：`reset-database.sh` 需要能改目标库、能建库、并能把新库交给原 owner 的角色，**不要求 superuser**。具体检查（全部只读，缺哪一项就只读失败）：
  - 目标库的 owner 必须就是当前连接角色（或当前角色是 superuser）——`ALTER DATABASE ... RENAME` / `ALLOW_CONNECTIONS` 要求库所有权；
  - 非 superuser 角色必须拥有 `CREATEDB`；
  - 非 superuser 角色必须能对原 owner 角色 `SET ROLE`（即拥有其成员资格），否则 `createdb --owner=<原 owner>` 会被拒绝；
  - `pg_dump` 必须能读取库内全部表；备份步骤会在任何数据库变更前验证这一点；
- **敏感产物**：配置 YAML、冻结库和全库备份都可能含真实凭据；不得提交、粘贴到日志或上传公共存储；
- **本地备份**：默认位于 `${XDG_STATE_HOME:-$HOME/.local/state}/kk-studio/maintenance/backup`，目录为
  `0700`、文件为 `0600`，可通过 `--work-dir` 覆盖。浏览器下载的 YAML 不由脚本设置权限，须自行妥善保管；
- **维护后操作**：确认配置与重连，按需恢复 Plugin 认证；验收完成后按部署策略归档或清理 YAML、备份和冻结库。

#### 清理冻结快照

重建默认保留所有冻结库，不自动过期或删除。配置导入、关键功能与备份恢复能力验证通过，
确认不需要快速切回重建前的数据库后，使用独立清理模式：

```bash
./scripts/ops/reset-database.sh --database kk_studio --cleanup-snapshots --dry-run
./scripts/ops/reset-database.sh --database kk_studio --cleanup-snapshots
```

连接来源与 reset 相同。预览列出库名、大小和数量；真实执行要求输入目标库名确认，
`--yes` 仅用于已授权的非交互执行。没有匹配项时直接成功退出。

只删除名称严格匹配 `<目标库>_pre_YYYYMMDDTHHMMSSZ`、禁止连接且不是模板的数据库，
并排除目标库与维护库。**范围包含最新快照，不额外保留一份**。当前业务库可保持在线；
清理需要每个快照的所有权或 superuser，不需要 `CREATEDB`、备份工具或备份目录。
它不执行重建，也不创建或删除本地备份、配置 YAML、S3 对象。

脚本在删除前检查整批权限和会话，并在确认后、每次删除前重新核对快照 OID、名称和冻结状态。
预览后新建的快照不纳入本次删除；清理期间不要并发重建、改名、解冻或替换快照。
出现状态变化或删除失败立即停止，不强杀连接。已完成的删除逐项输出且不能回滚，
后续恢复只能使用保留的全库备份和匹配的对象存储数据。

### 共享数据面开发顺序

在本机 preview 上遵循以下顺序：

1. 开始前检查 Git 状态并保留并行修改，不覆盖未提交工作。
2. 对实际变更执行定向测试；Java 关键路径同时遵守覆盖率门禁。
3. 普通 Frontend 变更由 Vite HMR 生效；Java 变更先构建，再用 `./scripts/dev/shared-preview.sh restart`
   重启受管的 Backend/Vite，不需要重建任何容器。
4. 重启前提交源码和必要的 durable 进度；重启只在当前回合内短暂中断 preview 的连接。
5. 验证 Backend health、Frontend、应用事件 WebSocket 后再继续下一轮。
6. 功能达到可验收状态后提交变更并报告验证和已知风险；只有获得发布授权后才 push 目标分支，涉及
   processor/runtime 等异步执行路径的改动必须附带自动化测试证据。

获得发布与部署授权后的协作顺序是：

```text
modify dev
  -> targeted tests
  -> commit and push dev
  -> GitHub publishes kk-studio:dev
  -> update the remote app container to that tag and restart it
  -> observe and validate the entry point and Daemon reconnect
  -> merge dev into main
  -> main workflow runs the full gates and publishes kk-studio:main
```

以下变更可能使本机代码与远端 Worker 不兼容，不能仅凭本机 preview 完成端到端验收；遇到它们时应
先评估远端镜像切换；若需要空库，由数据所有者按独立维护流程批准数据范围与恢复方案：

- 未合入 `main` 的 Flyway migration 或破坏性 schema 变更；
- 删除或重命名持久 JSON 字段、数据库枚举值或 wire 字段；
- 改变 Work/Invocation 状态机、claim/lease/fencing 语义；
- 改变 S3 object key、Blob 引用计数或 cleanup 生命周期；
- 需要重建镜像与重启远端容器，或使共享 durable 状态在不同镜像下不可读的数据变更。

同步 preview 与异步 Worker 可以使用不同提交，但必须遵守同一 durable 契约。
触发上述不兼容边界时先统一版本，再恢复共享数据面的写入。

源码仓库、Dockerfile 和 image layer 只保存环境变量名与无敏感默认值。数据库、S3、Provider、
入口代理和 Daemon registration credential 由外部私密环境文件在运行时注入，本机 preview 的
credential 只存在于 owner-only 配置文件，两者都不进入 Git、镜像、命令参数或报告。

## 报告目录

所有 report 目录都被 Git ignore；每个入口保留 timestamped run 和 latest 副本：

```text
reports/e2e/
  <runId>/{report.md,summary.json,cases/,artifacts/,logs/}
  latest/{report.md,summary.json,cases/,artifacts/,logs/}
  LATEST_RUN.txt

reports/performance/
  <timestamp>-<id>/{report.md,summary.json}
  latest/{report.md,summary.json}
  LATEST_RUN.txt

reports/reliability/
  <timestamp>-regression-<pid>/{report.md,summary.json,iterations/}
  latest-regression/
  LATEST_REGRESSION_RUN.txt
  <runId>/{report.md,summary.json,cases/,artifacts/}
  latest-agent/
  LATEST_AGENT_RUN.txt

reports/supply-chain/
  <timestamp>-<pid>/{backend-sbom,frontend-sbom,frontend-audit,backend-audit,image,logs/,summary.md,summary.json}
  latest/
  LATEST_RUN.txt
```

`latest-agent` 是目录副本，不是 symlink。Supply-chain 报告包含 backend/frontend SBOM、
frontend npm audit、Dependency-Check HTML/JSON/SARIF、App/Daemon 镜像扫描的 Trivy JSON、image id/digest、
smoke log 和 summary。

分布式 E2E 在销毁栈前收集脱敏日志：`logs/distributed-<service>.log` 是容器标准输出，
`logs/distributed-app-a/` 和 `logs/distributed-app-b/` 是容器 `/app/logs` 中的文本 `.log` 文件。
压缩归档和符号链接不复制；节点或日志目录不可用时继续采集其他节点。

## 清理与故障排查

开发循环自己的清理是 `./scripts/dev/shared-preview.sh stop` 或 `./scripts/dev/app.sh stop`；本地与测试栈、
分布式栈和可靠性栈的清理命令、
保留与删除语义见[部署与运行](deployment.md#清理)。[deploy/test](../../deploy/test/README.md) 与
performance 入口每次运行都会自行清理 PostgreSQL/MinIO/test network，`--distributed` 入口在退出时
清理双节点栈。

| 现象 | 先执行 | 边界 |
| --- | --- | --- |
| JDK/compile/checkstyle 失败 | `"$JAVA_HOME_21/bin/java" -version`；`env JAVA_HOME="$JAVA_HOME_21" mvn -B -ntp test-compile` | 必须是 JDK 21；validate 只检查静态规则，不能证明编译通过 |
| Frontend 找不到依赖或 Playwright | `npm --prefix frontend ci`；`npm --prefix frontend run test` | 依赖由 [`package-lock.json`](../../frontend/package-lock.json) 固定 |
| dev 端口占用 | `./scripts/dev/app.sh status`；`ss -ltnp \| grep -E ':18080\|:5173'` | 先确认监听者归属；换端口或设 `DEV_KILL_PORTS=false`，不要默认强杀不属于本次开发的服务 |
| 本机 preview 启动即失败 | `./scripts/dev/shared-preview.sh status`；核对 `SHARED_PREVIEW_ENV_FILE` 指向的文件 | 必须是绝对路径的 owner-only 普通文件；权限、属主、未知键或缺值都 fail closed，输出不回显文件内容 |
| local app unhealthy | `docker compose -f deploy/local/compose.yaml ps`；`docker compose -f deploy/local/compose.yaml logs app postgres` | 先确认 PostgreSQL health，再检查 `/actuator/health` |
| Canvas test 健康失败 | `COMPOSE_PROFILES=app docker compose -p kk-studio-canvas-test -f deploy/test/compose.yaml ps`；同参数执行 `logs` | 检查 MinIO bucket、mock `/health`、ffmpeg/ffprobe/kk-studio-heif-probe |
| E2E 只跑少数 case | `node scripts/dev/verify/e2e/run-matrix.mjs --list`；确认 `--real`、`--with-tools`、`--with-canvas-storage`、`--with-canvas-function` | 通过 `requires` 和 level 过滤是当前行为 |
| 真实 Provider 不可用 | 检查 `--list-env` 列出的变量是否非空；单模型时加上相同的 `--real-model ID` | 只用宿主同步器；不要放入 Compose/image/container |
| reliability 环境未 READY | `./scripts/dev/verify/reliability/stack.sh status`；`./scripts/dev/verify/reliability/stack.sh logs app daemon` | `inspect` 先检查 non-root、volume 和 gateway |
| 敏感数据门禁失败 | `node scripts/dev/verify/repository/check-sensitive-data.mjs` | 只按输出的规则和位置排查；不要把完整敏感值复制到日志或 Issue |
| performance/supply-chain 失败 | 阅读 `reports/performance/latest/report.md` 或 `reports/supply-chain/latest/summary.md` | 阈值、在线源、JSON 完整性和 zero-vulnerability 都不能放宽 |
| proxy 下 build 失败 | 检查 `HTTP_PROXY`/`HTTPS_PROXY`、`CANVAS_TEST_BUILD_NETWORK`；再执行基础设施 smoke | 离线 smoke 对可解析 proxy 默认使用 host build network；performance 仅自动处理 loopback proxy，代理值不进入 runtime 镜像 |

---

上级：[系统设计](../system-design.md)。相关文档：[部署与运行](deployment.md)、
[本地一键启动栈](../../deploy/local/README.md)、[Canvas/Storage 隔离测试栈](../../deploy/test/README.md)、
[Environment Daemon 安装与运行](environment-daemon.md)。
