# kk-studio

KK Studio 是面向可信团队的 Agent 协作工作台。成员可以在浏览器里一起查看对话和画布，让 Agent 在指定机器上读写文件、运行命令，并在托管 IDE 里核对改动。

想先试用，按[快速开始](#快速开始)启动服务，再[完成第一次对话](#完成第一次对话)。想了解一次请求如何执行、断线后如何恢复，从[系统设计](docs/system-design.md)开始。

> Studio 使用内置用户登录与资源授权。默认本地栈只监听 `127.0.0.1`；部署到局域网或公网前，必须配置 TLS 和访问控制。

## 主要功能

| 能力 | 用途 |
| --- | --- |
| 协作空间（ChatSpace） | 成员共用会话和画布，可以从历史对话另开分支、设置定时任务，也能共享个人 Agent 和执行环境 |
| 模型目录 | 设置模型服务商（Provider）、模型 ID、上下文限制、能力、变体和价格。模型组可在请求失败时按规则切换模型 |
| Agent | 内置 Agent 由 Server 调用模型，可配置提示词、工具、技能和子代理；本地 Agent 使用执行环境上的原生程序 |
| 执行环境（Environment） | 通过守护进程（Daemon）在指定机器上读写和搜索文件、执行命令、使用语言服务和托管 IDE |
| 画布（Canvas） | 通过节点组织文本与媒体，运行插件函数裁剪图片、生成内容或调用 ComfyUI 工作流 |

当前内置模型协议包括 OpenAI Chat Completions、OpenAI Responses、Anthropic
Messages 和 Google Gemini。

## 选择运行方式

| 目标 | 入口 | 适合场景 |
| --- | --- | --- |
| 先运行起来 | [`deploy/local`](deploy/local/README.md) | 推荐给首次使用者；Docker Compose 启动 App、PostgreSQL 和 MinIO |
| 修改源码 | [`scripts/dev/app.sh`](scripts/dev/app.sh) | Backend + Vite 开发；需要 JDK 21、Maven、Node/npm、curl、jq、lsof 和已配置的数据服务 |
| 部署到服务器 | [部署与运行](docs/operations/deployment.md) | Fat JAR、容器、多节点、外部 PostgreSQL/S3 与反向代理 |

**启动 Studio 和创建对话会话是两步。** Compose 启动服务但不安装执行环境。新建会话需要可用的 Agent、已就绪的执行环境（Environment）和该机器上已有的绝对工作目录，即使只发送文字也一样。空间里已有共享环境时，无需自己安装 Daemon。创建画布不要求绑定环境。

## 快速开始

前置条件：Git、Docker Engine 和 Docker Compose v2。

```bash
git clone https://github.com/fengwk/kk-studio.git
cd kk-studio
docker compose -f deploy/local/compose.yaml up -d --build --wait
```

首次构建会在容器中下载 Maven、Node 和镜像依赖，本机不需要安装 JDK 或 npm。启动完成后：

- 打开 <http://localhost:8080/>
- 健康检查：`curl -fsS http://localhost:8080/actuator/health`
- 查看 App 日志：
  `docker compose -f deploy/local/compose.yaml logs -f app`

本地栈使用 `dev` profile，首次启动时不预置 Provider、Model 或 Agent。登录信息见[本地一键启动栈](deploy/local/README.md)。

## 完成第一次对话

登录后进入默认空间，或选择团队邀请你加入的空间。已有可用的共享 Agent 和在线环境，可以直接跳到[创建会话](#创建会话)。以下以在本机配置内置 Agent 为例。

### 准备 Agent

1. 打开设置中的 [Provider](http://localhost:8080/settings/providers)，新建 Provider。
   - 选择上游实际使用的协议：`openai`、`openai_responses`、`anthropic` 或 `google`。
   - 填写 Base URL；上游需要认证时再填写 API Key。保存后的密钥不会在 UI 中回显。
2. 打开 [Model](http://localhost:8080/settings/models)，新建 Model。
   - 选择刚创建的 Provider。
   - `Name` 在自己的模型和模型组中唯一；`Model ID` 必须是上游接口接受的真实模型标识，可先点击
     “从 Provider 拉取模型”再选择。
   - 按上游能力填写上下文、最大输出、输入类型、Tools、Reasoning、Variant 与价格；
     “目录默认参数”可为常见模型一键填入这些值。
3. 打开 [Agent](http://localhost:8080/settings/agents)，新建 Agent。
   - 选择 Model，填写系统提示词。
   - 第一次对话可以先不配置 Tools、Agent Skills 或 Subagents。

如果使用本地 Agent（Local），在 Agent 设置里选择宿主机上的原生运行时，如 Codex。模型由原生程序调用，无需先在 Studio 创建 Provider 和 Model。

### 接入执行环境

先确认服务账号的权限。**Daemon 以启动账号的权限访问主机，不提供文件系统沙箱。** 同机试用可用本机地址。连接另一台电脑时，请通过目标机可访问的 HTTPS 地址打开 Studio。

1. 在设置的[环境页面](http://localhost:8080/settings/environments)创建卡片，按需填写备注、Bash、LSP 和代理配置。在线 Daemon 会尝试应用新配置，无需重装。保存后请核对卡片上的配置状态。
2. 打开卡片的安装弹窗，选择目标操作系统，点击**“复制安装命令”**。
3. 在目标电脑的 Bash（Linux/macOS）或 PowerShell（Windows）中粘贴并运行。请在 30 分钟内使用命令，不要分享。
4. 等待安装弹窗显示「已连接」。若需调用文件、命令或代码检索工具，在内置 Agent 的配置里启用相应工具。

每张卡片独立安装。重装保留工作区，卸载默认保留卡片数据。安装前提、目录、LSP、升级和卸载见 [Environment Daemon 安装与运行](docs/operations/environment-daemon.md)。

### 创建会话

1. 回到协作空间，选择「新建会话」，填写标题，选择 Agent 和在线环境。
2. 在该环境中选择一个现有目录，或填写它的绝对路径。确认后点击「创建会话」。环境与目录绑定在会话上，同一会话的对话分支共用它们。
3. 在对话框发送第一条消息。若调用失败，分支中会保留错误；调试视图可查看请求预览、活动调用的请求和执行事件。

如果找不到环境，先确认卡片在线、当前空间有权使用该环境。浏览器所在电脑的目录不一定存在于执行环境中。

## 停止与清理

```bash
# 停止容器，保留 PostgreSQL 和 MinIO 数据
docker compose -f deploy/local/compose.yaml down

# 删除容器和数据卷，下一次从空数据重新初始化
docker compose -f deploy/local/compose.yaml down -v
```

端口、远程访问、数据卷和所有可覆盖参数见
[本地一键启动栈](deploy/local/README.md)。

## 开发与验证

源码开发使用 JDK 21。配置好 PostgreSQL、MinIO 和所需环境变量后，通过统一脚本管理
Backend 与 Vite：

```bash
./scripts/dev/app.sh start
./scripts/dev/app.sh status
./scripts/dev/app.sh logs all
./scripts/dev/app.sh stop
```

脚本默认启动 Vite `http://127.0.0.1:5173`、Backend
`http://127.0.0.1:18080`，并使用 `e2e` profile；它与上文监听 `8080` 的本地 Compose
栈是两条独立运行路径。要把本机 preview 指向远端部署已有的 PostgreSQL/S3，改用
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
| [系统设计](docs/system-design.md) | 三端协作、一次请求的执行过程、状态保存与中断恢复 |
| [Canvas](docs/server/canvas/README.md) | 资源编辑与 Function 运行 |
| [文档入口](docs/README.md) | 顶层架构、开发与运维文档入口 |

## 安全与许可证

- Provider credential、MCP bearer token、Daemon registration token 和部署密钥不得提交到
  源码、镜像或 seed。
- PostgreSQL 保存业务事实，MinIO/S3 保存附件和媒体对象；对外部署时应同时保护两者。
- 安全漏洞请按 [Security Policy](SECURITY.md) 通过 GitHub 私密渠道报告，不要在公开
  Issue 中披露。

本项目采用 [Apache License 2.0](LICENSE)。
