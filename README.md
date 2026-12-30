# kk-studio

KK Studio 是一个面向个人和团队的 Agent 工作台。你可以用协作空间（Chat Space）按项目或主题组织工作，通过对话让 Agent 在指定的执行环境里完成任务。

例如，你可以让 Agent 在自己的机器上修复失败的测试，在托管 IDE 里核对改动。需要协作时，可以把可信的同事加入同一空间，一起查看执行过程，按需共享 Agent 和执行环境。

第一次使用，先读[产品概览](docs/product/README.md)，了解怎样在 [Chat Space](docs/product/concepts/chat-space.md) 里组织个人工作、与同事协作。想直接试用，按[快速开始](#快速开始)启动服务，再[完成第一次对话](#完成第一次对话)。

> Studio 使用内置用户登录与资源授权。默认本地栈只监听 `127.0.0.1`；部署到局域网或公网前，必须配置 TLS 和访问控制。

## 主要功能

| 能力 | 用途 |
| --- | --- |
| 协作空间（Chat Space） | 用目录整理会话，从历史对话另开分支，设置定时任务。空间可以独自使用，也可以与团队共用 |
| 模型目录 | 设置模型服务商（Provider）、模型 ID、上下文限制、能力、变体和价格。模型组可在请求失败时按规则切换模型 |
| Agent | 内置 Agent 由 Server 调用模型，可配置提示词、工具、技能和子代理；本地 Agent 使用执行环境上的原生程序 |
| 执行环境（Environment） | 通过守护进程（Daemon）在指定机器上读写和搜索文件、执行命令和托管 IDE；内置与本地 Agent 在活跃执行中通过 `kk-cli lsp` 使用该机器的语言服务 |

当前内置模型协议包括 OpenAI Chat Completions、OpenAI Responses、Anthropic
Messages 和 Google Gemini。

## 选择运行方式

| 目标 | 入口 | 适合场景 |
| --- | --- | --- |
| 先运行起来 | [`deploy/local`](deploy/local/README.md) | 推荐给首次使用者；Docker Compose 启动 App、PostgreSQL 和 MinIO |
| 修改源码 | [`scripts/dev/app.sh`](scripts/dev/app.sh) | Backend + Vite 开发；需要 JDK 21、Maven、Node/npm、curl、jq、lsof 和已配置的数据服务 |
| 部署到服务器 | [部署与运行](docs/operations/deployment.md) | Fat JAR、容器、多节点、外部 PostgreSQL/S3 与反向代理 |

**启动 Studio 和创建对话会话是两步。** Compose 启动服务但不安装执行环境。新建会话需要可用的 Agent 和已就绪的执行环境（Environment）。可选择托管工作区，也可指定该机器上已有的绝对工作目录。空间里已有共享环境时，无需自己安装 Daemon。

## 快速开始

准备 Git、Docker Engine 和 Docker Compose v2 后，在准备存放项目的目录运行：

```bash
git clone https://github.com/fengwk/kk-studio.git
cd kk-studio
docker compose -f deploy/local/compose.yaml up -d --build --wait
```

打开 <http://127.0.0.1:8080/>。本地 HTTP 模式下，主站与 IDE 必须使用相同主机名和不同端口。首次登录、构建前提、健康检查与日志见[本地一键启动栈](deploy/local/README.md)。

## 完成第一次对话

界面默认英文。以下步骤使用中文名称，可先到 [Settings → Preferences](http://127.0.0.1:8080/settings/preferences) 切换语言。

登录后进入默认空间，或选择团队邀请你加入的空间。Studio 管理员身份不代替空间成员资格。已有可用的共享 Agent 和就绪环境，可以直接跳到[创建会话](#创建会话)。以下以在本机配置内置 Agent 为例。

### 准备 Agent

1. 打开设置中的 [Provider](http://127.0.0.1:8080/settings/providers)，新建 Provider。
   - 选择上游实际使用的协议：`openai`、`openai_responses`、`anthropic` 或 `google`。
   - 填写 Base URL；上游需要认证时再填写 API Key。保存后的密钥不会在 UI 中回显。
2. 打开 [Model](http://127.0.0.1:8080/settings/models)，新建 Model。
   - 选择刚创建的 Provider。
   - `Name` 在自己的模型和模型组中唯一；`Model ID` 必须是上游接口接受的真实模型标识，可先点击
     “从提供商拉取模型”再选择。
   - 按上游能力填写上下文、最大输出、输入类型、Tools、Reasoning、Variant 与价格；
     “目录默认参数”可为常见模型一键填入这些值。
3. 打开 [Agent](http://127.0.0.1:8080/settings/agents)，新建 Agent。
   - 选择 Model，填写系统提示词。
   - 第一次对话可以先不配置 Tools、Agent Skills 或 Subagents。

如果使用本地 Agent（Local），先[接入执行环境](#接入执行环境)，在 Agent 设置里绑定该环境并选择宿主机上的原生运行时，如 Codex。创建会话时要选择同一环境。模型由原生程序调用，无需先在 Studio 创建 Provider 和 Model。

### 接入执行环境

先确认服务账号的权限。**Daemon 以启动账号的权限访问主机，不提供文件系统沙箱。** 工作目录不限制访问范围，只向可信成员共享环境。同机试用可用本机地址。连接另一台电脑时，请通过目标机可访问的 HTTPS 地址打开 Studio。

1. 在设置的[环境页面](http://127.0.0.1:8080/settings/environments)创建卡片，按需填写备注、Bash 和代理配置。在线 Daemon 会尝试应用新配置，无需重装。保存后请核对卡片上的配置状态。
2. 打开卡片的安装弹窗，选择目标操作系统，点击**“复制安装命令”**。
3. 在目标电脑的 Bash（Linux/macOS）或 PowerShell（Windows）中粘贴并运行。请在 30 分钟内使用命令，不要分享。
4. 等待安装弹窗显示「已连接」。若需调用文件、命令或代码检索工具，在内置 Agent 的配置里启用相应工具。

每张卡片独立安装。重装保留工作区，卸载默认保留卡片数据。安装前提、目录、LSP、升级和卸载见 [Environment Daemon 安装与运行](docs/operations/environment-daemon.md)。

### 创建会话

1. 回到协作空间，选择「新建会话」，填写标题，选择 Agent 和已就绪的环境。
2. 在该环境中选择一个现有目录，或填写它的绝对路径。确认后点击「创建会话」。环境与目录绑定在会话上，同一会话的对话分支共用它们。
3. 在对话框发送第一条消息。若调用失败，分支中会保留错误；调试视图可查看请求预览、活动调用的请求和执行事件。

如果找不到环境，先确认卡片已就绪、环境所有者账号已启用。借用他人的 Agent 或环境时，还要确认所有者已将它共享给当前空间。浏览器所在电脑的目录不一定存在于执行环境中。

## 停止与清理

停止服务、保留或删除数据卷的命令及影响见[本地一键启动栈](deploy/local/README.md)。

## 开发与验证

源码开发使用 JDK 21。先按[开发者手册](docs/dev/README.md#准备本机数据服务)启动 PostgreSQL、MinIO 并设置环境变量，再通过统一脚本管理
Backend 与 Vite：

```bash
./scripts/dev/app.sh start
./scripts/dev/app.sh status
./scripts/dev/app.sh logs all
./scripts/dev/app.sh stop
```

脚本默认启动 Vite `http://127.0.0.1:5173`、Backend
`http://127.0.0.1:18080`，与上文监听 `8080` 的本地 Compose 栈独立。默认使用 `e2e` profile，后端就绪后会把配置完整的 Provider 凭据写入对应的预置记录，请使用隔离数据库。

要把本机预览指向远端部署已有的 PostgreSQL/S3，改用
[`scripts/dev/shared-preview.sh`](scripts/dev/shared-preview.sh)：它读一份 owner-only 配置文件里的
endpoint 与凭据，设置 `prod` profile 并关闭本机 Flyway 与 Harness worker。直接运行 `app.sh` 并指定
`SHARED_PREVIEW_ENV_FILE` 时也必须满足这三项要求，否则不会执行子命令。**这不是只读模式**，操作会影响共享数据，请先获得授权。配置文件模板见
[`scripts/dev/shared-preview.env.example`](scripts/dev/shared-preview.env.example)。依赖服务和环境变量
配置见[开发者手册](docs/dev/README.md)。

按改动选择检查，Java 命令假设 `JAVA_HOME_21` 指向 JDK 21：

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -f server/pom.xml -B -ntp test
npm --prefix client/web run test
npm --prefix client/web run lint
npm --prefix client/web run build
(cd environment && CGO_ENABLED=0 go test ./...)
node scripts/dev/verify/repository/check.mjs
node scripts/dev/verify/repository/check-sensitive-data.mjs
```

完整的本地测试、E2E、覆盖率、可靠性、性能和供应链入口见
[测试、E2E 与 CI](docs/dev/testing-and-ci.md)。

## 文档

| 文档 | 从这里解决什么问题 |
| --- | --- |
| [本地一键启动栈](deploy/local/README.md) | Compose 服务、端口、参数、日志和数据清理 |
| [Environment Daemon](docs/operations/environment-daemon.md) | 安装、注册、常驻、升级和本机状态 |
| [部署与运行](docs/operations/deployment.md) | Fat JAR、镜像、部署拓扑和运行配置 |
| [开发者手册](docs/dev/README.md) | 开发环境、编码约定、架构规则、测试 CI 与文档维护规范 |
| [第一个改动](docs/dev/first-change.md) | 跟着练习修改接口、页面和测试 |
| [术语表](docs/glossary.md) | 产品、接口和代码中的概念 |
| [系统设计](docs/system-design.md) | 三端协作、一次请求的执行过程、状态保存与中断恢复 |
| [文档入口](docs/README.md) | 按产品使用、技术开发和部署维护选择阅读路径 |

## 安全与许可证

- Provider credential、MCP bearer token、Daemon registration token 和部署密钥不得提交到
  源码、镜像或 seed。
- PostgreSQL 保存业务事实，MinIO/S3 保存附件和媒体对象；对外部署时应同时保护两者。
- 安全漏洞请按 [Security Policy](SECURITY.md) 通过 GitHub 私密渠道报告，不要在公开
  Issue 中披露。

本项目采用 [Apache License 2.0](LICENSE)。
