# 文档导航

首次使用从[项目 README](../README.md)开始；理解代码先读[系统设计](system-design.md)。
模块文档说明具体契约和实现，运行指南提供配置、命令与安全操作路径。[共享 Workspace](workspace-membership.md)说明当前代码中的成员访问、定时执行和空库切换要求。

## 我现在要做什么

| 任务 | 从这里开始 |
| --- | --- |
| 第一次运行并完成对话 | [项目 README](../README.md)，随后查看 [本地栈](../deploy/local/README.md) |
| 把本机文件、命令和 LSP 提供给 Agent | [Environment Daemon 安装与运行](operations/environment-daemon.md) |
| 核对 Environment、Daemon、工作区、IDE 与会话恢复状态 | [Harness Environment](modules/harness-environment.md) 与 [IDE](modules/ide.md) |
| 修改源码并选择合适的检查 | [开发与测试](operations/development-and-testing.md) |
| 判断跨模块改动会影响哪些行为 | [架构边界核查](architecture-boundaries.md) |
| 修改页面或共享 UI，保持紧凑与一致 | [Frontend：视觉与交互语言](modules/frontend.md#视觉与交互语言) |
| 理解 Harness 的架构、库表、模型字段、执行与接口 | [Harness](workspace-harness.md) |
| 理解工作区的产品概念和模型 | [产品设计与模型映射](workspace-design.md) |
| 核对共享空间的成员分配、资源访问、定时执行与数据库切换 | [共享 Workspace 与数据库精简](workspace-membership.md) |
| 核对工作区操作的接口、事务和事件 | [交互与底层链路](workspace-interactions.md) |
| 修改工作区的颜色、间距、焦点和组件样式 | [视觉语言与组件体系](workspace-ui.md) |
| 理解 Workspace 与受管 IDE 的装配、开窗、回收与主题预览 | [Workspace 与受管 IDE 实现](workspace-implementation.md) |
| 核对 Resource URI、技能内容与 Session 持有关系 | [Platform：Resource URI 与 Session 持有](modules/platform.md#resource-uri-与-session-持有) |
| 核对内置工具与异步委派的行为契约 | [内置工具与异步委派](modules/builtin-tools.md) |
| 运行仓库脚本，先确认命令、前置条件与副作用 | [脚本入口索引](../scripts/README.md) |
| 新增构建期 Plugin 并判断是否需要修改 Settings 前端 | [Platform：新增 Plugin](modules/platform.md#新增-plugin)，随后查看 [Plugins](modules/plugins.md) 与 [Frontend：Plugin 设置](modules/frontend.md#plugin-设置) |
| 构建 Fat JAR、容器或服务器部署 | [部署与运行](operations/deployment.md) |
| 运行隔离的 Canvas/Storage 测试栈 | [Canvas/Storage 隔离测试栈](../deploy/test/README.md) |
| 理解一次请求如何执行和恢复 | [系统设计](system-design.md) |
| 使用 Canvas 资源与 Function | [Canvas](modules/canvas.md) |
| 核对数据库关系、约束与基线 | [Schema](modules/schema.md)及 [`V1__schema.sql`](../schema/src/main/resources/db/migration/V1__schema.sql) |
| 理解 Provider、Model、Agent 的用户归属、存储与 HTTP 投影 | [Platform Catalog](modules/catalog.md) |
| 判断用户被分配了什么、谁可以使用环境和模型 | [账号关联与资源归属](modules/schema.md#账号关联与资源归属)与 [成员使用路径](workspace-membership.md#从登录到使用执行资源) |
| 评审 Agent 工作站整体重构（目标设计） | [整体架构重构方案](architecture-refactor.md)、[完整重构执行计划：并行分工、验收与发布](architecture-refactor-execution.md) |
| 报告安全漏洞 | [Security Policy](../SECURITY.md) |

## 按代码区域理解系统

先读[系统设计](system-design.md)，再进入正在修改的代码区域。

### Agent 状态机与扩展

| 文档 | 回答的问题 |
| --- | --- |
| [Harness Runtime](modules/harness-runtime.md) | Session、Entry Tree、Thread、Invocation、Work 和 Processor 如何推进 Agent？Tool、Contributor 与内置工具约定什么契约？ |
| [Harness Agent Builtin](modules/harness-agent-builtin.md) | Builtin Driver 如何冻结并物化模型请求、推进 MODEL Work、处理流式、重试、模型组与自动压缩？ |
| [Local Agent](modules/local-agent.md) | 如何通过宿主 journal 对账，以及如何区分逻辑终态与进程退出？ |
| [Platform：Harness 持久化与调度](modules/platform.md#harness-持久化与调度) | Runtime 状态如何映射到 PostgreSQL，并通过 claim、lease 和 realtime 恢复？ |
| [Harness Model](modules/harness-model.md) | 模型契约、Provider 请求、SSE、reasoning replay、用量与计价和上游错误如何处理？ |
| [内置工具与异步委派](modules/builtin-tools.md) | 文件与技能资源读取、LSP 生命周期和持久 task 委派使用什么统一契约？ |
| [Common](modules/common.md) | 领域错误、严格 JSON、URI 编码、ResourceRef、ResultContent 与 InputSchema 共享哪些契约？ |

### Environment 与主机能力

| 文档 | 回答的问题 |
| --- | --- |
| [Harness Environment](modules/harness-environment.md) | Environment 身份与能力契约如何定义？Platform 连接服务如何管理 Daemon 协议、会话、route lease、调用所有权和上传票据？ |
| [Environment Daemon](modules/daemon.md) | 独立主机进程如何执行文件、命令、LSP 与二进制上传？ |

### 平台

| 文档 | 回答的问题 |
| --- | --- |
| [Platform](modules/platform.md) | Catalog、Plugin、工作区归属、Storage、Environment 与外部系统如何编排？ |
| [Platform Catalog](modules/catalog.md) | Provider、Model、Agent 如何按用户存储、关联并投影为 HTTP 与工作区选择数据？ |
| [Platform Plugin API](modules/platform-plugin-api.md) | 构建期 Plugin 与宿主共享哪些纯 SPI、实例如何按类型交出产品域贡献、凭据与资源端口契约是什么？ |
| [Plugins](modules/plugins.md) | 内置的 ComfyUI、Media、MiniMax Mavis 和 OpenCLI 插件如何配置、认证与提供能力？ |
| [Schema](modules/schema.md) | 唯一 Flyway baseline、表关系、seed 与数据库约束是什么？ |
| [Durable Work](modules/work.md) | 后台调度如何共用一张 mailbox 表、数据库时钟租约与唤醒通道？ |
| [Mux 线协议](modules/mux.md) | 浏览器、Studio 与 Daemon 的长连接如何定界、加密、多路复用和流控？ |

### 应用

| 文档 | 回答的问题 |
| --- | --- |
| [Canvas](modules/canvas.md) | Graph 聚合、typed command 与 Function run 如何定义、持久化和终结？ |
| [Workspace](modules/workspace.md) | 空间管理、成员访问、资源放置和定时任务如何分工？ |
| [ChatSpace](modules/chat-space.md) | ChatSpace 的准入、目录与撤权事务如何协作？ |
| [IDE](modules/ide.md) | Chat 内同源 code-server 视图如何经 Daemon 命令通道、权威快照与复用数据连接打开、恢复和转发？ |

### 组合根与前端

| 文档 | 回答的问题 |
| --- | --- |
| [Web](modules/web.md) | Spring Boot composition root 如何按 Maven dependency 装配可选 Plugin、HTTP、WebSocket、Worker 和生命周期？ |
| [Frontend](modules/frontend.md) | 浏览器如何把 durable Snapshot 与 lossy realtime 合并为可恢复体验？ |

## 仓库与文档维护

- [Apache License 2.0](../LICENSE) 说明代码许可。
- 入口、协议或行为变化时，同步更新其唯一事实源和所有指向它的导航。
- 本地源码、测试、脚本和配置在文档中使用可点击的相对链接；协议值、命令和配置键使用
  反引号。
- E2E case inventory 由
  [`scripts/dev/verify/e2e/run-matrix.mjs`](../scripts/dev/verify/e2e/run-matrix.mjs) 的 `--list` / `--docs`
  输出生成，文档只说明如何选择和运行矩阵。
- 从仓库根目录执行 [`scripts/dev/verify/repository/check.mjs`](../scripts/dev/verify/repository/check.mjs) 检查固定布局、
  标题、链接、模块依赖与表归属。
