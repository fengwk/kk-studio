# 脚本入口索引

这里收录宿主上的安装、开发、验证与数据库维护入口。Daemon 默认安装官方 release，脚本下载到主机就能用，**无需源码 checkout**；开发、验证、发布资产暂存和数据库维护依赖仓库中的代码或配置，以下路径按仓库根目录书写。需要定位仓库的入口通常优先使用 `KK_STUDIO_REPO_ROOT`，否则从脚本位置寻找 worktree 根，具体参数以各入口帮助为准。

Compose、Dockerfile 与容器内 entrypoint 留在 [deploy](../deploy/local/README.md)。不要把宿主脚本与容器启动入口混用。

## 安装与管理 Daemon

| 平台 | 入口 | 所需环境与行为 |
| --- | --- | --- |
| Linux / macOS | [daemon/install.sh](daemon/install.sh) | Bash、curl、SHA-256 工具（Daemon 作为独立可执行文件发行，无需宿主安装 Go、Node 或 JDK；code-server 另带 Node 运行时）；Linux 需 `systemctl --user`，macOS 需当前用户 GUI 登录域 |
| Windows 10/11 | [daemon/install.ps1](daemon/install.ps1) | PowerShell 5.1/7、ScheduledTasks、可用的 Bash（Daemon 作为独立可执行文件发行，无需宿主安装 Go、Node 或 JDK；code-server 另带 Node 运行时）；当前用户交互登录期间运行 AtLogOn 计划任务，不是 Windows Service |

从 Studio 的安装弹窗复制命令，在目标主机运行即可绑定卡片、安装对应的官方发行版并启动受管服务。安装器按完整卡片选择器 `<部署 UUID>.<环境数字 ID>` 提供 `install` / `update` / `status` / `uninstall`，以及 `help`。安装和更新都使用明确的发行版本并校验归档 SHA256；`install` 还需要 Studio origin 和环境变量 `KK_STUDIO_BIND_CODE`，安装器只通过 stdin 把绑定码交给 `kk-cli daemon bind`。`update` 保留现有绑定。详情与三平台排错见 [Environment Daemon 安装与运行](../docs/operations/environment-daemon.md)。

`status` 检查本机服务或计划任务，不证明已连接 Studio。服务处于 active、已加载或任务正在运行时返回 `0`，不存在返回 `1`，已安装但未处于上述状态返回 `3`。`uninstall` 默认删除该卡片的本机服务、程序和技能目录，保留配置、凭据及其他用户数据。只有显式传入 `--delete-card-data`（Windows 为 `-DeleteCardData`）才删除整张卡片的本机目录，均不删除 Studio 中的卡片。

验证安装器契约时，测试替身代替网络与服务管理命令，不注册真实 systemd/launchd 服务，测试入口见
[测试、E2E 与 CI](../docs/dev/testing-and-ci.md#daemon-安装与发行归档回归)。

## 日常开发

| 任务 | 入口 | 前置条件与影响 |
| --- | --- | --- |
| 本机 Backend + Vite 生命周期 | [dev/app.sh](dev/app.sh) `start` / `stop` / `restart` / `status` / `logs` / `tail` | JDK 21、Maven、Node/npm、curl、jq、lsof，PostgreSQL/S3 配置；默认重新构建后端、按需安装前端依赖，启停时默认终止占用 18080/5173 端口的进程，日志在 `runtime/dev` |
| 连接外部存储的本机预览 | [dev/shared-preview.sh](dev/shared-preview.sh)，同上子命令 | 复用 app 入口，另需 owner-only 配置文件，默认 `$HOME/.config/kk-studio/shared-preview.env`；固定 prod、禁用 Flyway 与本机 Harness worker，仍可能写入共享数据，须先获授权 |
| 发行包统一装配 | [dev/package-distribution.sh](dev/package-distribution.sh) `[--all-modules]` `[--clean]` `[extra mvn args...]` | JDK 21、Maven、Node 24；按内容摘要复用 `runtime/cache/ide-static` 暂存 IDE 静态资产、构建前端静态产物，再以 `-f server/pom.xml -Pdistribution` 装配 `server/web/target/kk-studio-web-<version>.jar` |
| 离线生成 VS Code 主题预览 | [dev/preview/vscode-theme/build.py](dev/preview/vscode-theme/build.py) `--output <绝对目录>` | Python 3.10+ 标准库；读取前端语义 token，输出声明式 VSIX 和 JSON，不安装扩展、不改用户设置；[预览与撤销](dev/preview/vscode-theme/README.md) |
| 将 `docs/` 编译为离线互链 HTML | [dev/docs/build-html.mjs](dev/docs/build-html.mjs) `[docs/...]` `[--check]` | Node 22+；优先复用已有 `htmlview`（支持 `HTMLVIEW_BIN`），缺失时自动通过 `npx skills add fengwk/html-view-skill` 安装到已忽略的 `.workspace/skills/`（可用 `--no-install` 关闭）；把指定或全部 `docs/**/*.md` 镜像输出到 `reports/docs/**/*.html` 并重写跨文档 `.md` 链接 |

外部存储预览配置模板：[dev/shared-preview.env.example](dev/shared-preview.env.example)。`app.sh` 的 e2e profile 可同步完整的真实 Provider 凭据对，不要把带真实凭据的启动误当成完全离线操作。操作说明见[开发者手册](../docs/dev/README.md)。

## 验证入口

只改一个模块时，先跑[定向测试](../docs/dev/testing-and-ci.md#按意图选择本地检查)。需要跨端验证时，先区分要观察的是页面、节点接管，还是模型的真实回答。启动 Daemon 不等于调用付费模型。

### 端到端测试（E2E）与隔离栈

`run.sh --list` / `--docs` 只列出 [API 矩阵](dev/verify/e2e/run-matrix.mjs)注册的用例，不启动测试栈。UI 用例 ID 查[页面入口](dev/verify/e2e/ui-smoke.mjs)和 [Composer 用例集](dev/verify/e2e/ui/composer-matrix.mjs)，用 `run.sh --ui --only CASE_ID` 选择。报告、筛选与复现见[测试、E2E 与 CI](../docs/dev/testing-and-ci.md#e2e)。

| 任务 | 入口 | 前置条件与影响 |
| --- | --- | --- |
| 默认免费 L1 API 用例集 | [dev/verify/e2e/run.sh](dev/verify/e2e/run.sh) | JDK 21（`JAVA_HOME_21` 或 `JAVA_HOME`）、Maven、Node 24/npm、前端依赖、curl、lsof 和 Docker Compose；入口启动本次专用的 Backend/Vite 与依赖栈，退出时清理；报告在 `reports/e2e` |
| 真模型、Tool、Branch、UI 扩展 | 同一 E2E 入口：`--real`、`--real-model <idSuffix>`、`--with-tools`、`--with-branch`、`--ui` | `--real` 会向真实 Provider 发请求，可能计费；默认需 4 组 `TEST_*` URL/key。`--real-model` 隐含 `--real`，只需所选模型的凭据对；`--with-branch` 也隐含 `--real`。真实模型、工具和 UI 模式都启动 Daemon，需 Go 1.27.4；UI 另需 Playwright。真实图片用例需 `--real --with-storage`，真实附件工具用例还需 `--with-tools`。 |
| 免费双节点用例集 | 同一 E2E 入口：`--distributed` | 本机 Docker Unix socket、Compose v2、Git、curl、OpenSSL、`JAVA_HOME` 指向 JDK 21、Node 24、前端依赖与 Chromium；不能与 real/tools/branch/UI/storage 组合。退出清卷；[同提交制品复验](../docs/dev/distributed-e2e.md#复验同一批发行制品)另有入口 |
| 双节点栈生命周期 | [dev/verify/e2e/distributed.sh](dev/verify/e2e/distributed.sh) | 同上，单独管理栈时用 `up` 启动、`down --volumes` 删除容器、网络和数据卷；不执行用例 |
| 本机免费性能基线 | [dev/verify/performance/run.sh](dev/verify/performance/run.sh) | Docker、Node；构建隔离测试镜像、短时压测，报告在 `reports/performance`，不是无 Docker 的纯离线构建 |
| 确定性可靠性回归 | [dev/verify/reliability/regression.sh](dev/verify/reliability/regression.sh) | JDK 21、Maven、realpath、setsid、Python 3（ElementTree）、Docker（PostgreSQL Testcontainers）；反复执行指定 JUnit 集合，报告在 `reports/reliability` |
| 可靠性隔离栈 | [dev/verify/reliability/stack.sh](dev/verify/reliability/stack.sh) | 本机 Docker Unix socket、Compose v2、curl、Node、OpenSSL、JDK 21；[启动与隔离检查](../deploy/test/README.md#可靠性栈预检)不调用模型。snapshot 需 `PI_ANCHOR` 与 `PI_BASE_ANCHOR` 指向干净的 Git 工作树，创建/删除隔离栈与数据卷 |
| Agent 可靠性用例集 | [dev/verify/reliability/run-agent-matrix.mjs](dev/verify/reliability/run-agent-matrix.mjs) | `--list` 离线列出用例；实际运行需已配置 MiniMax 的可靠性栈和快照，调用付费模型；`--max-cost-usd` 只在各用例启动前检查 |
| SBOM、依赖与镜像漏洞检查 | [dev/verify/supply-chain/run.sh](dev/verify/supply-chain/run.sh) `sbom` / `audit` / `image` / `all` | 按子命令需 JDK 21/Maven、Node/npm、Docker、git 与网络；访问 registry、NVD/漏洞库，报告在 `reports/supply-chain`；`test` 只运行脚本测试 |
| 隔离栈应用 smoke | [dev/verify/smoke/offline-workspace.sh](dev/verify/smoke/offline-workspace.sh) | Docker；构建测试镜像并检查媒体工具、PostgreSQL、MinIO 与 HTTP mock，`--with-app`（另需宿主 Node 24）启动应用并覆盖 Blob 预签名上传与 create-only 保护、OpenCLI 插件连通、部署与用户身份、Chat Space 创建与无版本目录读取；`--with-session`（隐含 `--with-app`）再覆盖 Daemon 驱动的 Chat Space Session 对话，需要已就绪 Environment；创建/删除栈与数据卷 |

### 仓库、契约与互操作

| 任务 | 入口 | 前置条件与影响 |
| --- | --- | --- |
| 文档与仓库结构 | [dev/verify/repository/check.mjs](dev/verify/repository/check.mjs) | Node，只读 |
| 主题映射与 VSIX 结构 | [dev/preview/vscode-theme/check.py](dev/preview/vscode-theme/check.py) | Python 3.10+ 标准库，临时目录双次构建；检查 token、语法高亮、包结构与基础对比度，不启动 VS Code |
| [传输契约与运行时清单](dev/verify/generated-contracts/README.md) | [dev/verify/generated-contracts/check.sh](dev/verify/generated-contracts/check.sh)（更新用 [write.sh](dev/verify/generated-contracts/write.sh)） | Go 1.27.4、JDK 21、Maven、Node、前端依赖、`protoc` 和 `protoc-gen-go`；检查 HTTP 类型、协议代码与样例、能力 Schema 与版本、本地运行时和数据库约束。`write.sh` 会改写生成物，须审阅差异。Maven `verify` 不执行该脚本或 Go 测试 |
| 跨语言互操作 | [mux-interop.sh](dev/verify/mux-interop.sh) / [production-interop.sh](dev/verify/production-interop.sh) | JDK 21、Maven、Go、Node 24、Docker 和 Chromium；后者需 Linux amd64、Python 3.10+、curl、tar 和 `sha256sum`，下载并校验运行时、构建前端并验证真实 IDE 与本地回合，详见[互操作验收](../docs/dev/testing-and-ci.md#跨语言与真实-ide-验收) |
| 项目版本一致性 | [check-version-alignment.mjs](dev/verify/repository/check-version-alignment.mjs) | Node；核对服务端、Daemon、IDE 扩展、前端和可选的 `RELEASE_TAG`，拒绝脚本写死发行 JAR 版本 |
| 当前代码树敏感数据门禁 | [dev/verify/repository/check-sensitive-data.mjs](dev/verify/repository/check-sensitive-data.mjs) | Node、git，只读；命中只报告规则与位置，不回显敏感值 |
| Git 历史敏感数据审计 | [dev/verify/repository/check-sensitive-history.mjs](dev/verify/repository/check-sensitive-history.mjs) | Node、git；扫描本地可见 refs 与当前树，可选抓取公开 PR refs 到隔离临时仓库；`--baseline` 只让门禁忽略该 revision 已可达对象里的命中，报告仍完整；Daemon Release 同时检查公开 PR refs，以上一个发布 tag 为基线，之后新出现的高置信度命中或扫描不完整时停止，脱敏报告留在 runner 临时目录；超过 2 MiB 的内容与 LFS 指针只计数、不读取扫描内容，不影响退出码 |

本地脚本通过不等于发布通过。按[流水线触发条件](../docs/dev/testing-and-ci.md#ci-流水线与报告目录)区分 `dev` 镜像构建、手动只验证和 `main` 发布；下方归档暂存也不会触发发布。

## 发布与数据库维护

| 任务 | 入口 | 前置条件与影响 |
| --- | --- | --- |
| 暂存 Daemon 发布资产 | [daemon/prepare-release.sh](daemon/prepare-release.sh) `<release-tag> <os> <arch>` | 发布流程以 [`environment/`](../environment/README.md) 的 Go 源码构建平台二进制，并将 `ide-extension/`、受管 code-server、LocalAgent bridge 与许可文件打入发行归档；可用 `IDE_ARCHIVE_DIR` 指向与应用打包共用的官方 code-server 归档目录，指定后缺包或 SHA-256 不符即失败，不回退到下载；Node 许可和 npm 依赖仍需单独获取。本步骤不上传发布 |
| 备份、冻结旧库、建空库 | [ops/reset-database.sh](ops/reset-database.sh) | psql/pg_dump/pg_restore/createdb、Node，owner 或 superuser 且有建库权限、无其它会话；完整备份与校验写仓库外，旧库改名禁连接，按原元数据建空库；非 `--yes` 需交互确认 |

配置导出与导入在产品的「设置 → 同步」完成。个人配置 YAML 不含 Provider 凭据或环境注册令牌，但分享前仍须检查自填内容。
数据库入口不管理服务生命周期。连接参数优先级为 CLI → `VPS_POSTGRES_*` → 标准 libpq；不从命令行接收密码，不交互询问口令，缺凭据直接失败。先用 `--dry-run` 看重建计划；reset 不执行 Flyway，空库 Schema 初始化由外部流程完成。完整步骤见[共享数据库重建](../docs/dev/README.md#共享数据库重建)。

## 目录与维护边界

- `dev/`、`daemon/`、`ops/` 分别持有开发验证、Daemon 安装发布与数据库维护入口。
- `dev/verify/<capability>/tests` 放对应脚本测试和资源；从仓库根目录运行 `bash scripts/dev/ci/test-scripts.sh`，与 CI 的 `repository_tests` 一样执行脚本和部署 mock 测试。测试目录不是公开操作入口。
- [dev/lib](dev/lib/) 共享开发自动化实现；[ops/lib](ops/lib/) 共享数据库维护实现。同目录的 `cases`、`ui`、`fixtures`、`lib` 属于实现细节，不把它们单独承诺为用户命令。
- 新增入口时维护这里的用途、前置条件与副作用；参数细节放入口帮助和对应操作文档，不在索引重复源码流程。
