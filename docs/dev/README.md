# 开发者手册

第一次修改源码，从本机开发栈开始。日常只验证本次改动涉及的行为；全量测试、覆盖率和跨平台构建由 CI 执行。

```mermaid
---
title: 开发流程
---
flowchart TD
  Dev["本地开发<br>编码 · 定向测试"] --> Gate["仓库门禁<br>格式 · 边界 · 契约"]
  Gate --> Docs["文档同步<br>Markdown · 离线 HTML"]
  Docs --> CI["CI 验收与发布<br>全量测试 · 镜像 · Daemon"]
```

- 第一次改代码，跟着[第一个改动](first-change.md)走一遍接口、类型生成、页面和测试。
- 新增模块、依赖或数据表前，先核对[架构规则与边界](architecture-rules.md)。
- 选择定向测试或排查 CI 失败，查[测试、E2E 与 CI](testing-and-ci.md)。
- 验证多客户端协作、跨节点接管与部署隔离，按[端到端验收矩阵](distributed-e2e.md)核对操作与结果。
- 改动文档或构建离线阅读版，查[文档维护规范](docs-guide.md)。

## 前置条件与工具链

| 工具 | 版本与约束 |
| --- | --- |
| **JDK 21** | 确保 `JAVA_HOME` 指向 JDK 21（`maven.compiler.release=21`）；多 JDK 环境下可额外设置 `JAVA_HOME_21` 覆盖，仓库脚本统一优先读取 `JAVA_HOME_21` 并回退 `JAVA_HOME` |
| **Go** | `1.27.4`（[`environment/go.mod`](../../environment/go.mod)），逐字节校验 Go 协议代码需使用与 CI 相同版本的 [`protoc`](../../.github/actions/protoc/action.yml) 和 [`protoc-gen-go`](../../.github/workflows/daemon-ci.yml) |
| **Node / npm** | [`client/web/package-lock.json`](../../client/web/package-lock.json) 锁定依赖；CI 与容器构建统一使用 Node `v24.21.0`；运行 E2E（含分布式/UI 用例）前执行 `npm --prefix client/web ci` |
| **Git** | Server 读取技能仓库需要支持 `http.curloptResolve` 的 HTTPS Git（可用 `git help --config` 确认）；技能来源集成测试还需要 `git http-backend`。 |
| **Docker & 工具** | Docker + Compose v2、`curl`、`jq`、`lsof`；数据库维护脚本需要 PostgreSQL 客户端工具；其测试要求 PostgreSQL 17 或更高且各工具主版本一致的客户端 |
| **宿主媒体探针** | 运行媒体探针/上传测试时 `PATH` 须包含 `ffprobe` 与编译自 [`kk-studio-heif-probe.c`](../../deploy/local/media/kk-studio-heif-probe.c) 的 `kk-studio-heif-probe` |

**JDK 21 虚拟线程约束**：全部服务端生产代码适用，阻塞等待须使用 `ReentrantLock` / `Condition`，禁止在 `synchronized` 或 `ConcurrentHashMap` 的 `compute` / `computeIfAbsent` / `merge` 计算函数内等待锁、条件、future、数据库或网络；`check.mjs` 拒绝 `Object.wait` / `notify`。[`server/web/pom.xml`](../../server/web/pom.xml) 的 Surefire 固定 `-Djdk.virtualThreadScheduler.parallelism=2` 模拟双核宿主机。

## 日常开发循环

三端源码分别位于 [`server/`](../../server/pom.xml)（Java/Maven）、[`client/web/`](../../client/web/package.json)（浏览器）和 [`environment/`](../../environment/README.md)（Go 守护进程与 CLI）。

Server 根 POM [`server/pom.xml`](../../server/pom.xml) 当前包含的子模块有：[common](../../server/common)、[mux](../../server/mux)、[schema](../../server/schema)、[work](../../server/work)、[harness](../../server/harness)、[platform](../../server/platform)、[apps](../../server/apps)、[plugins](../../server/plugins)、[web](../../server/web)。

### 准备本机数据服务

`app.sh` 只管理 Backend 和 Vite。Backend 启动前需要可连接的 PostgreSQL，以及已存在的 S3 桶；**对象存储没有默认配置，缺少任一必填项都会启动失败**。首次开发可复用[本地 Compose](../../deploy/local/README.md)中的 PostgreSQL 和 MinIO，不启动其中的 App：

```bash
docker compose -f deploy/local/compose.yaml up -d --wait postgres minio
docker compose -f deploy/local/compose.yaml run --rm minio-init   # 创建桶，可重复执行
```

不要在第一条命令中加入 `minio-init`：它正常退出后，`--wait` 仍会返回失败。如果 Compose 的 App 已在运行，先执行 `docker compose -f deploy/local/compose.yaml stop app`，避免它和源码启动的 Backend 同时处理同一个库的任务。

在准备运行 `app.sh` 的终端设置：

```bash
export SPRING_PROFILES_ACTIVE=dev
export KK_STUDIO_STORAGE_S3_ENDPOINT=http://127.0.0.1:9000
export KK_STUDIO_STORAGE_S3_REGION=us-east-1
export KK_STUDIO_STORAGE_S3_BUCKET=kk-studio
export KK_STUDIO_STORAGE_S3_ACCESS_KEY=kk-studio
export KK_STUDIO_STORAGE_S3_SECRET_KEY=kk-studio
```

`dev` 默认连接 `127.0.0.1:5432/kk_studio`，与上述 Compose 一致。`app.sh` 不指定 profile 时使用 `e2e`，默认连接另一个库 `kk_studio_e2e`，Compose 不会创建它。改过 PostgreSQL 端口、库名或账号时，另设 `KK_STUDIO_DB_URL`（如 `jdbc:postgresql://127.0.0.1:25432/kk_studio`）、`KK_STUDIO_DB_USER` 和 `KK_STUDIO_DB_PASSWORD`。

### 启动本机开发栈

[`scripts/dev/app.sh`](../../scripts/dev/app.sh) 统一管理 Backend 与 Vite 开发进程（`start | stop | restart | status | logs | tail`，默认 `127.0.0.1:18080` 与 `127.0.0.1:5173`，`SPRING_PROFILES_ACTIVE=e2e`）：

```bash
./scripts/dev/app.sh start     # 停旧端口 → 构建 server/web/target/kk-studio-web-<version>.jar → 启动 Backend & Vite
./scripts/dev/app.sh status
./scripts/dev/app.sh logs all  # 支持 backend | frontend | all
./scripts/dev/app.sh stop
```

脚本默认会终止占用 `18080` 和 `5173` 的进程，不希望如此时先设 `DEV_KILL_PORTS=false`。首次启动会下载 Maven 和 npm 依赖。启动后打开 <http://127.0.0.1:5173/>，用 `kkstudio` / `kkstudio` 登录；界面默认英文，可在 Settings → Preferences 切换。

| 现象 | 处理 |
| --- | --- |
| Backend 报 `kk-studio.storage.s3.… must not be blank` | 当前终端缺少上面的对象存储变量 |
| Backend 报 `S3 bucket readiness check failed` | 确认 MinIO 正在运行，并重新执行 `minio-init` |
| 数据库 `kk_studio_e2e` 不存在 | 设置 `SPRING_PROFILES_ACTIVE=dev`，或自行创建该库 |
| 端口被占用 | 用 `BACKEND_PORT`、`FRONTEND_PORT` 改端口，或停止占用端口的进程 |
| 其他启动失败 | 运行 `./scripts/dev/app.sh logs all` |

要测试执行命令或托管 IDE，还需在界面创建执行环境并安装 Daemon。

常用环境变量：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `BACKEND_PORT` / `FRONTEND_PORT` | `18080` / `5173` | 本机监听端口 |
| `DEV_WORK_DIR` | `runtime/dev` | 进程 PID 文件与日志目录 |
| `DEV_KILL_PORTS` | `true` | `start`、`restart`、`stop` 默认也会终止占用这两个端口的其他进程。设为 `false` 仍会停止 PID 文件记录的进程，启动时端口未释放则报错 |
| `DEV_SKIP_PACKAGE` | `false` | 设为 `true` 时按 Git 修订标记复用 JAR（非 Git 目录只检查存在性）；未提交的源码改动需重新打包 |
| `DEV_SKIP_NPM_INSTALL` | `false` | 跳过按需安装前端依赖 |
| `DEV_READY_TIMEOUT_SECONDS` | `90` | 等待服务就绪的超时秒数 |
| `LOG_LINES` | `120` | `logs` 命令默认输出行数 |
| `JAVA_OPTS` | 空 | 传递给后端 JVM 的额外启动参数 |
| `SHARED_PREVIEW_ENV_FILE` | 空 | 连接外部存储预览时指定的私有配置文件绝对路径 |

需要从空库验证首次引导时，设置 `SPRING_PROFILES_ACTIVE=dev`。默认 `e2e` 会预置 Provider，仅短生命周期同步器读取 `TEST_*` 写入数据库，后端与 Vite 不继承这些变量。`app.sh` 不启动 Daemon。凭据同步失败时，脚本输出日志、停止本次启动的 Backend 并返回同步器的退出码，不启动 Vite。

### 本机预览连接外部存储

[`scripts/dev/shared-preview.sh`](../../scripts/dev/shared-preview.sh) 让本机应用连接已有部署的 PostgreSQL 和 S3。**关闭本机迁移与 Harness 后台执行不等于只读。** 登录、修改配置或提交消息仍可能写入共享数据。先取得数据所有者授权，需要隔离时使用本地独立栈。

- **本机进程角色**：预览脚本自动设置 `SPRING_PROFILES_ACTIVE=prod`、`SPRING_FLYWAY_ENABLED=false` 和 `KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED=false`。直接调用 `app.sh` 并指定 `SHARED_PREVIEW_ENV_FILE` 时，必须自行设置这三项；否则脚本在执行任何子命令前报错，不会停止或启动服务。
- **配置文件要求**：默认读取 `$HOME/.config/kk-studio/shared-preview.env`。须为当前用户所有的普通文件，不能是符号链接，也不能授予组或其他用户任何权限。按[模板](../../scripts/dev/shared-preview.env.example)逐行填写 `KEY=VALUE`，未知键、缺项或空值都会阻止执行。
- **切换本机 Daemon 地址**：从对应环境卡片复制最新安装命令覆盖安装以更换 Studio 地址并保留工作区数据。

## 编码、格式与安全约定

### Java 格式与 Checkstyle

- **Spotless 格式**：统一使用 Google Java Format `1.18.0`（`GOOGLE`）+ `removeUnusedImports` + `importOrder`（`#,,fun.fengwk.kkstudio,javax,java`），`validate` 阶段自动全仓检查；
- **Checkstyle 规则**：Java 代码体内禁止全限定类名（优先 import），控制流分支体（`if` / `else` / `for` / `while` / `do`）必须显式使用 `{}`（含 test 源码）；
- **代码风格与依赖**：DTO / DO / 配置对象优先用 Lombok，日志优先 `@Slf4j`；仅声明直接使用的依赖。

```bash
# JAVA_HOME_21 指向 JDK 21。替换模块名和正则，仅格式化本次改动的 Java 文件。
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp -pl <module> spotless:apply '-DspotlessFiles=<regex>'
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp validate
```

### 测试与契约约定

- **测试分层**：纯逻辑写单元测试，数据库/协议/跨组件写集成测试，不为凑层次重复同一断言；
- **测试数据与注释**：长篇或结构化测试数据放在 `src/test/resources` 对应包目录。测试注释只解释为何需要特定替身、真实入口或间接观测，不写步骤流水账。
- **代码注释与报错文案**：
  - 公开 API 与 Javadoc 只写类型表达不了的返回值区分、抛错条件、副作用、取消与持久性。
  - 包级注释（`package-info.java`）说明职责与依赖方向；内部注释只写锁序、跨模块不变量、安全边界与反直觉失败行为，删掉复述流程的注释。
  - 报错诊断（RFC 9457 `detail` 与 CLI 报错）点出失败对象或路径、违反的规则与修正方向，去敏且不写内部调用叙事。
  - Prompt、工具描述、CLI 帮助与 UI 词条按行为对待，改动同步更新对应测试与快照。英文 UI 统一用句首大写（Sentence case，如 `Git worktrees`）。
- **覆盖率参考**：关键逻辑核心路径行覆盖率目标 ≥ 90%（分支覆盖率参考，构建门禁以各模块 POM 为准）；
- **生成契约同步**：变更 HTTP 控制器、Protobuf 控制协议或 Harness 能力 Schema 时，用 [`write.sh`](../../scripts/dev/verify/generated-contracts/write.sh) 刷新并用 [`check.sh`](../../scripts/dev/verify/generated-contracts/check.sh) 校验（按需递增 [`capability-versions.json`](../../server/platform/daemon-server/src/main/protocol/capability-versions.json) 版本）；
- **敏感数据与版本一致**：
  - 敏感数据门禁：`node scripts/dev/verify/repository/check-sensitive-data.mjs`（命中只报规则与位置，不回显值）；
  - 版本一致性门禁：`node scripts/dev/verify/repository/check-version-alignment.mjs`。以根 POM 的项目版本为准，同步各级 Maven 模块的项目父版本、 `kk-studio.version`、[DaemonVersion](../../environment/internal/config/version.go)、[IDE 扩展版本](../../environment/ide-extension/package.json)、前端 `package.json` 和 `package-lock.json` 的 `version` 及锁文件 `packages[""].version`。设置 `RELEASE_TAG` 时也核对去掉 `v` 的版本。脚本不得写死发行 JAR 版本。

## 贡献流程

1. 从最新的 `dev` 创建分支，一个分支只处理一件事。外部贡献者先 Fork 仓库。
2. 改代码、测试和受影响的文档。按[测试手册](testing-and-ci.md#按意图选择本地检查)运行与改动有关的检查。
3. 提交前运行 `node scripts/dev/verify/repository/check.mjs` 和 `node scripts/dev/verify/repository/check-sensitive-data.mjs`。
4. 提交说明用英文祈使句概括结果，例如 `Show read-only tools in the Agent editor`。
5. 向 `dev` 发起 Pull Request，写明解决的问题、行为变化和已运行的检查；界面改动附截图。PR 会触发 Java、前端和仓库检查。
6. 维护者验证 `dev` 后再合入 `main`。`main` 运行全部检查并发布镜像，Daemon 发布规则见下一节。

安全漏洞按 [Security Policy](../../SECURITY.md) 私密报告，不要写进公开 Issue 或 PR。

## 构建产物与版本发布

| 目标 | 命令 | 产物与说明 |
| --- | --- | --- |
| 构建发行 Fat JAR | [`scripts/dev/package-distribution.sh`](../../scripts/dev/package-distribution.sh) `[--all-modules]` `[--clean]` | `server/web/target/kk-studio-web-<version>.jar`（先构建 `client/web` 与复用缓存的 IDE 静态资源，再以 `-f server/pom.xml -Pdistribution` 装配） |
| 暂存 IDE 静态资源 | `node scripts/dev/lib/stage-ide-static.mjs <out> [archive-dir]` | 按 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json) 逐文件校验五平台共享 code-server 静态资源 |
| 暂存 Daemon 发行归档 | `bash scripts/daemon/prepare-release.sh v<version> <os> <arch>` | 含 `kk-cli`、`ide-extension` 与受管 code-server 运行时 |

- **Daemon 发布规则**：修改 [`environment/`](../../environment/README.md) 或影响 Daemon 行为的共享模块、依赖或打包配置时，必须升级项目统一版本号；验证通过并合入 `main` 后，推送与版本一致的 `v<version>` tag 触发 [`daemon-release.yml`](../../.github/workflows/daemon-release.yml)，并确认新版 GitHub Release 及其 5 平台归档与 SHA256 校验文件发布完成（不覆盖已有版本资产）。

## 共享数据库重建

重建须经数据所有者批准。先导出配置，再停写、断开其他会话并保持独占维护。备份、冻结原库并建空库后，只由一个实例初始化 V1，再导入配置，验收后清理。

### 配置导入与导出

在「设置 → 同步」操作。导出文件不包含会话和工作区数据，不能替代数据库备份。

- **个人配置（`kk-studio-user-config-v1`）**：导出 Provider / Model / Agent / Environment / Plugin 依赖闭包，不导出 Provider 凭据和环境注册令牌，但可能包含启动参数、插件配置和提示词，分享前须检查内容；两步导入先预检再确认，同名冲突不覆盖，硬错误整份拒绝。
- **系统设置（`kk-studio-system-settings-v1`）**：仅管理员可单独导入、导出，非管理员收到 `403 ADMIN_REQUIRED`。导出省略 `backendNetwork` 与 `mux_static_key`。导入拒绝包含 `backendNetwork` 的文件，按目标实例当前版本更新，保留其完整网络设置。

### 备份与重建脚本

入口脚本为 [`scripts/ops/reset-database.sh`](../../scripts/ops/reset-database.sh)：

| 参数 / 约束 | 说明 |
| --- | --- |
| 模式 | `--dry-run`（仅预览计划）、`--yes`（跳过交互确认）、`--work-dir`（默认 `${XDG_STATE_HOME:-$HOME/.local/state}/kk-studio/maintenance/backup`）、`--cleanup-snapshots` |
| 连接与权限 | 参数优先级：CLI → `VPS_POSTGRES_*` → 标准 libpq（禁止命令行传密码，`--no-password`）；超级用户可直接执行，非超级用户须为目标库 owner 且具 `CREATEDB`，且能用 `pg_dump` 读取全部业务表；脚本不校验客户端版本（仅测试要求客户端 ≥ 17 且主版本一致） |
| 行为与测试 | 在仓库外生成并校验逻辑备份，将旧库改名冻结为 `<db>_pre_YYYYMMDDTHHMMSSZ` 并禁连，按原元数据建空库（不执行 Flyway）；脚本测试：`node --test scripts/ops/tests/*.test.mjs` |

脚本不会踢出已有连接。目标为模板库、禁连库或维护库，存在其他会话、自定义数据库 ACL、数据库级角色设置或同名快照时，重建会被拒绝。`pg_restore --list` 只验证备份目录可读，不代表已经验证恢复。

改名开始后若出错，脚本根据目标库、快照库与临时库的 OID 判断切换是否完成。仅确认尚未切换且原库已改名时，才尝试清理本次创建的临时库并恢复原库。已切换不自动回滚，身份不明或查询失败时停止恢复。保持停写，重试前核对各库的 OID、库名、连接状态和备份位置。

验收后由快照所有者或超级用户单独执行 `--cleanup-snapshots --dry-run` 核对清单。移除 `--dry-run` 并确认库名（`--yes` 跳过确认）会永久删除所有符合 `<db>_pre_YYYYMMDDTHHMMSSZ` 的禁连快照库，**包括最新一份**。清理中途失败不会恢复已删除的快照，也不会删除备份文件或对象存储数据。

## 参考文档

- [脚本入口索引](../../scripts/README.md)：仓库内开发、验证、发布与运维脚本的入口索引

---

上级：[系统设计](../system-design.md)
