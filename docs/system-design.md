# 系统设计

**KK Studio 是分布式 Agent 协作平台**，围绕三个核心角色组织：

- **Client**：面向用户的交互端，负责呈现协作空间、发起操作与对话、接收实时事件，并按需与目标 Environment 建立端到端数据通道；
- **Server**：多节点无状态服务中枢，负责账号认证与个人目录、协作空间、持久化 Agent 执行内核，以及授权裁决与分布式任务调度；
- **Environment**：挂载到平台的执行环境，向 Agent 和用户提供文件系统、命令执行、代码智能（LSP）、原生 Agent 与 IDE 能力。

```mermaid
---
title: 系统协作架构
---
block-beta
  columns 3

  space
  Cloud(["☁ Model Provider"]):2

  block:clients["Clients"]
    columns 1
    C1["Client 1"]:::info
    C2["Client 2"]:::info
    C3["Client 3"]:::info
  end

  block:servers["Server 集群"]
    columns 1
    Harness["Builtin Harness"]:::ok
    S1["Server 1"]
    S2["Server 2"]
    S1 --- S2
  end

  block:envs["Environments"]
    columns 1
    LA["Local Agent"]:::ok
    E1["Environment 1"]
    E2["Environment 2"]
    E1 --- E2
  end

  space
  block:storage["数据存储"]
    columns 1
    DB[("状态数据库")]
    Obj[("对象存储")]
  end
  space

  mux["Mux"]:3

  Harness --> Cloud
  LA --> Cloud
  clients <--> servers
  servers <--> envs
  servers --> storage
  mux --> clients
  mux --> envs
```

平台以**状态数据库**作为唯一业务状态来源，以**对象存储**存放不可变二进制文件。跨角色长连接统一复用多路复用通道（Mux），首载、分页与缺口补齐走请求-响应接口。所有后台任务共用统一持久化任务队列，依靠租约在 Server 节点间容错接管。

## 角色与模块

| 角色 | 职责 | 代码模块 | 详细文档 |
| --- | --- | --- | --- |
| **Client** | 用户交互端与端到端数据入口 | [`frontend`](../frontend/package.json) | [Frontend](modules/frontend/README.md) |
| **Server** | 多节点服务中枢、执行内核与任务调度 | [`web`](../web/pom.xml) | [Web](modules/web/README.md) |
| **Environment** | 远端工作区能力、原生 Agent 与托管 IDE | [`daemon`](../daemon/README.md) | [Daemon](modules/daemon/README.md) |

## Server 架构

Server 是多节点无状态 Java 服务，所有节点运行相同构建产物，通过共享状态数据库与节点间多路复用通道对外提供一致能力。内部严格按 `L5 → L4 → L3 → L2 → L1` 单向向下分层。

```mermaid
---
title: Server 分层
---
block-beta
  columns 1

  L5["L5 · Server 入口"]:::info

  block:l4["L4 · 应用与插件"]
    columns 4
    CS["chat-space"]
    IDE["ide"]
    Canvas["canvas"]
    Plugins["plugins"]
  end

  block:l3["L3 · Platform"]
    columns 3
    PlatRT["platform-runtime"]
    DaemonSrv["daemon-server"]
    PluginAPI["plugin-api"]
  end

  block:l2["L2 · Harness"]
    columns 2
    Builtin["agent-builtin"]
    Local["agent-local"]
    HRT["harness-runtime"]:2
    Env["harness-environment"]
    Model["harness-model"]
  end

  block:l1["L1 · 基础共享"]
    columns 4
    Common["common"]:::ok
    Work["work"]:::ok
    Mux["mux"]:::ok
    Schema["schema"]:::ok
  end

  L5 --> l4
  l4 --> l3
  l3 --> l2
  l2 --> l1
```

### L5 · Server 入口

负责整个 Server 的启动装配、安全接入与停机排空，是唯一感知全部产品与插件的组装层：

- **Web**（[`web`](../web/pom.xml) · [文档](modules/web/README.md)）：汇总组装 L4–L1 模块、构建期插件与嵌入式前端资源；负责认证边界、严格协议校验、统一错误映射，以及 Client、Environment、Server 集群三类长连接接入。

### L4 · 产品应用与插件

面向具体协作场景的顶层产品能力与构建期扩展，仅向下依赖 Platform 与 Harness：

- **ChatSpace**（[`apps/chat-space`](../apps/chat-space/pom.xml) · [文档](modules/chat-space/README.md)）：协作空间与成员权限、个人资产共享、资源目录树（会话与画布管理）及定时排期。
- **Canvas**（[`apps/canvas`](../apps/canvas/pom.xml) · [文档](modules/canvas/README.md)）：画布图模型与命令规划、资源保护，以及扩展函数与后台运行调度。
- **IDE**（[`apps/ide`](../apps/ide/pom.xml) · [文档](modules/ide/README.md)）：托管 IDE 视图生命周期、独立源会话隔离、跨节点转发与端到端授权。
- **Plugins**（[`plugins`](../plugins/pom.xml) · [文档](modules/plugins.md)）：构建期内置插件，仅面向平台与画布纯 SPI 提供独立工具与扩展能力。

### L3 · Platform 平台层

产品无关的平台服务与多节点通信层，不依赖任何产品模块，向下适配 Harness 并对接 Environment：

- **Platform Runtime**（[`platform/runtime`](../platform/runtime/pom.xml) · [文档](modules/platform/README.md)）：内部按三层单向分层：L3 引擎适配（持久化与网关、人工交互、子任务与实时流）、L2 核心业务域（账号、系统设置与配置同步，以及个人目录、受管环境、对象存储与插件宿主，域间无环）、L1 集群通信（节点租约、跨节点 RPC、领域事件与双通道通知总线）。
- **Daemon Server**（[`platform/daemon-server`](../platform/daemon-server/pom.xml) · [文档](connection-and-capabilities.md)）：Environment 接入协议与多路复用服务端、能力版本协商、授权下发与单跳中继路由。
- **Plugin API**（[`platform/plugin-api`](../platform/plugin-api/pom.xml) · [文档](modules/platform-plugin-api.md)）：构建期插件纯 SPI，定义身份、配置与凭据、资源端口及独立工具接口。

### L2 · Harness 执行内核

独立于数据库与 Web 框架的持久化 Agent 执行内核，专注回合推进状态机与多协议抽象，详见 [Harness](modules/harness/README.md)：

- **Harness Runtime**（[`harness/runtime`](../harness/runtime/pom.xml)）：会话历史树、线程与工具状态机、退出证据账本与上下文压缩。
- **Builtin Agent**（[`harness/agent-builtin`](../harness/agent-builtin/pom.xml)）：驱动 Server 侧模型推理、流式响应、重试降级与工具调用循环。
- **Local Agent**（[`harness/agent-local`](../harness/agent-local/pom.xml)）：托管 Environment 上的原生 Agent，通过执行日志对账保证断线重连不重放。
- **Harness Model**（[`harness/model`](../harness/model/pom.xml)）：无状态多协议模型接口、流式解析与按次计价。
- **Harness Environment**（[`harness/environment`](../harness/environment/pom.xml)）：Environment 原子能力目录、传输接口与会话限额。

### L1 · 基础共享层

全仓共享的零业务耦合基础协议与工具，不依赖任何上层模块：

- **Common**（[`common`](../common/pom.xml) · [文档](modules/common.md)）：领域错误模型、严格 JSON 校验、URI 与资源引用编码及统一输入 Schema。
- **Mux**（[`mux`](../mux/pom.xml) · [文档](modules/mux.md)）：自定义双向多路复用线协议、帧定界、流控与优先级调度。
- **Work**（[`work`](../work/pom.xml) · [文档](modules/work.md)）：统一持久化任务队列与基于数据库时钟的租约认领引擎。
- **Schema**（[`schema`](../schema/pom.xml) · [文档](modules/schema.md)）：唯一数据库结构基线与各模块表归属边界。

### 关键架构约束

- **单向依赖与窄 SPI**：严格遵循 `L5 → L4 → L3 → L2 → L1`；下层需要上层只读事实或扩展能力时定义纯 SPI，由上层实现并在 L5 装配。
- **表归属独占**：状态数据库各表按模块严格划分写权，上层不绕过执行内核直写引擎表。
- **最短状态路径与事件异步**：状态变更只锁本域对象、只写本域数据，提交后发领域事件由下游在独立短事务中异步停止失权任务或恢复排期。
- **事务与外部 I/O 隔离**：模型推理、Environment 能力调用与对象存储读写全部运行在数据库事务外；长等待状态持久化挂起并释放工作线程。
- **契约单一来源与角色隔离**：前后端接口契约、Environment 线协议与能力 Schema 均从唯一源码自动生成；系统管理员仅管理账号与全局设置，不享有协作空间访问特权。详细规则见 [开发者手册](dev/README.md)。

## Client 架构

Client 是面向用户的交互端，不持有权威业务状态，也不保存上游模型凭据。当前实现为浏览器 Web 前端，内部严格按 `L4 → L3 → L2 → L1` 单向向下分层，其他客户端按同一协议接入，总览见 [Frontend](modules/frontend/README.md)。

```mermaid
---
title: Client 分层
---
block-beta
  columns 1

  L4["L4 · app"]:::info

  block:l3["L3 · features"]
    columns 4
    F1["chat-space"]
    F2["thread"]
    F3["canvas"]
    F4["environment"]
    F5["catalog"]
    F6["settings"]
    F7["account"]
    F8["extensions"]
  end

  block:l2["L2 · platform"]
    columns 3
    P1["workbench"]
    P2["mux"]
    P3["extensions"]
  end

  block:l1["L1 · shared"]
    columns 4
    S1["api"]:::ok
    S2["app-events"]:::ok
    S3["conflict"]:::ok
    S4["i18n"]:::ok
    S5["lib"]:::ok
    S6["shortcuts"]:::ok
    S7["ui"]:::ok
  end

  L4 --> l3
  l3 --> l2
  l2 --> l1
```

### L4 · App 入口层

负责应用根装配、路由分发与跨空间状态隔离：

- **App**（[`frontend/src/app`](../frontend/src/app/)）：根路由、登录会话门禁、按工作空间隔离的查询缓存与编译期扩展装配。

### L3 · Features 业务域

按产品领域拆分的独立业务模块，跨域依赖受静态白名单约束：

- **工作区业务**（[`frontend/src/features`](../frontend/src/features/)）：`chat-space`（空间与目录树）、`thread`（对话与执行流）、`canvas`（画布编辑与运行）与 `environment`（环境卡片、连接状态与 IDE 视图）。
- **个人目录与设置**（[`frontend/src/features`](../frontend/src/features/)）：`catalog`（Provider / Model / Agent）、`settings`（系统设置、插件与配置同步）、`account`（账号认证）与 `extensions`（工具渲染扩展）。

### L2 · Platform 客户端平台

面向业务域复用的客户端核心运行时能力，不依赖具体业务页面：

- **Workbench**（[`frontend/src/platform/workbench`](../frontend/src/platform/workbench/)）：多窗格布局树引擎与视图保活机制。
- **Mux 传输**（[`frontend/src/platform/mux`](../frontend/src/platform/mux/) · [文档](connection-and-capabilities.md)）：面向 Environment 的多路复用会话、直连与中继切换以及分块文件传输。
- **Extensions 宿主**（[`frontend/src/platform/extensions`](../frontend/src/platform/extensions/)）：编译期贡献点与只读扩展注册表。

### L1 · Shared 共享基础

无业务语义的通用基础设施与设计系统：

- **API 与事件通道**（[`frontend/src/shared`](../frontend/src/shared/)）：统一 HTTP 请求器及自动生成的接口契约（`api`）、单连接实时事件通道（`app-events`）与并发版本冲突处理（`conflict`）。
- **设计系统与通用库**（[`frontend/src/shared`](../frontend/src/shared/)）：零第三方依赖的共享 UI 组件库与主题 Token（`ui`）、多语言词典（`i18n`）、全局快捷键（`shortcuts`）及通用工具库（`lib`）。

### 关键架构约束

- **状态权威在服务端**：Client 通过单条长连接接收增量事件与追帧，首载、分页及断线缺口统一回读服务端权威接口。
- **按需端到端连接**：文件传输与 IDE 数据通道经 Server 授权后直连目标 Environment，网络受限时自动经 Server 中继。
- **会话与视图隔离**：认证会话受同源策略保护；托管 IDE 隔离在独立源运行，权限变动或切离页面时自动复核并回收视图。

## Environment 架构

Environment 是挂载到平台的远端执行环境，向 Agent 与用户提供真实工作区能力。当前通过跨平台守护进程 Daemon 实现，内部严格按 `L4 → L3 → L2 → L1` 单向向下分层，总览见 [Daemon](modules/daemon/README.md)。

```mermaid
---
title: Environment 分层
---
block-beta
  columns 1

  L4["L4 · kk-cli"]:::info

  block:l3["L3 · 能力层"]
    columns 4
    C1["coding"]
    C2["lsp"]
    C3["hostmcp"]
    C4["temp"]
    C5["localagent"]
    C6["ide"]
    C7["native"]
    C8["executionipc"]
  end

  block:l2["L2 · 能力框架"]
    columns 3
    H1["capability"]
    H2["runtime"]
    H3["toolcli"]
  end

  block:l1["L1 · 基础层"]
    columns 3
    B1["mux"]:::ok
    B2["protocol"]:::ok
    B3["card"]:::ok
    B4["config"]:::ok
    B5["transport"]:::ok
    B6["update"]:::ok
  end

  L4 --> l3
  l3 --> l2
  l2 --> l1
```

### L4 · kk-cli 入口层

单一跨平台可执行文件，统一提供守护进程与命令行工具入口：

- **kk-cli**（[`daemon/cmd/kk-cli`](../daemon/cmd/kk-cli/main.go) · [文档](modules/kk-cli.md)）：负责守护进程启停、环境绑定、宿主运维及 Agent 执行期子命令装配。

### L3 · 能力层

彼此独立的宿主能力与监管模块，按版本单独启停，单个能力不兼容不影响其余能力：

- **核心工作区能力**（[`daemon/internal/coding`](../daemon/internal/coding/)）：`coding`（文件读写、检索与命令）、`lsp`（语言服务器池）、`hostmcp`（宿主 MCP 服务）与 `temp`（临时文件配额与缓存）。
- **高级托管与进程监管**（[`daemon/internal/localagent`](../daemon/internal/localagent/)）：`localagent`（原生 Agent 托管桥接）、`ide`（受管 code-server 网关）、`native`（跨平台子进程树监管）与 `executionipc`（子进程本地回环调用边界）。

### L2 · 能力框架

连接能力实现与底层传输的调度层，不感知具体业务语义：

- **能力协商与运行**（[`daemon/internal/capability`](../daemon/internal/capability/) · [文档](connection-and-capabilities.md)）：`capability`（能力注册、版本协商与流路由）、`runtime`（连接生命周期与能力配置下发）与 `toolcli`（执行期命令转发与文件直传预算）。

### L1 · 基础层

保障受管环境稳定接入、授权裁决与自我维护的底层组件：

- **传输与运维基础**（[`daemon/internal/mux`](../daemon/internal/mux/) · [文档](modules/mux.md)）：多路复用传输（`mux`）、线协议编解码（`protocol`）、卡片目录与操作锁（`card`）、本地配置（`config`）、对象存储直传（`transport`）以及受管在线升级与回滚（`update`）。

### 关键架构约束

- **双 Agent 运行模式**：既作为 Builtin Harness 的无状态工具执行器返回退出证据，也可在本机托管 Local Agent 直接对接模型服务并通过本地日志与 Server 对账。
- **授权决策与执行分离**：Server 负责裁决与定期续期授权，Environment 按本机单调时钟本地放行或中止流，开流时不回查 Server。
- **宿主机权限边界**：Daemon 直接继承宿主机启动账号权限执行操作，不提供文件系统沙箱；共享 Environment 即共享该运行账号权限。

## 基础设施选型

系统追求部署简洁、无冗余中间件，所有核心基础设施围绕最小运维成本与强一致恢复能力选型。

### 核心技术选型

| 基础设施 | 当前选型 | 选型理由与职责 |
| --- | --- | --- |
| **状态数据库** | **PostgreSQL** | 唯一业务状态库（[Schema](modules/schema.md)）。凭借 ACID 事务、行锁与约束保障历史树、权限与幂等一致性，同时直接承担持久化任务队列租约调度（[Work](modules/work.md)）与实时通知分发，无需额外部署独立消息队列或分布式锁组件。 |
| **对象存储** | **S3 兼容对象存储** | 存放不可变二进制附件、派生图片与画布资产（本地默认 MinIO，生产可接任意 S3 兼容服务）。按内容哈希全局去重，文件读写全程脱离数据库事务，避免大载荷冲击数据库与服务内存。 |
| **长连接与传输** | **Mux + Noise + WebRTC P2P** | Client、Server 与 Environment 间的长连接统一复用自定义多路复用协议（[Mux](modules/mux.md)），单连接按需开流并独立流控；涉及 Environment 的连接全程端到端加密，优先 P2P 直连并在受限时经 Server 中继，具体拓扑与握手协议见 [连接与能力架构](connection-and-capabilities.md)。 |

### 分布式容错原则

- **通知可丢、状态唯一**：异步通知仅作低延迟唤醒提示；监听断开或消息丢失时由周期轮询自动补漏并触发订阅全量同步。
- **节点崩溃租约接管**：后台任务与路由连接均带租约超时，节点异常退出后由其余 Server 节点接管；外部结果不明的调用记录为未确认事实，不盲目重放。
- **滚动发布平滑排空**：停机前停止新任务认领，等待在途执行自然结束并主动释放连接与路由租约。
- **幂等与版本防乱序**：写操作通过幂等键精确重放，异步写回通过租约与版本号校验丢弃过期或迟到结果。
- **端到端断线对账**：Client 断线重连后按游标追帧或回读快照；Environment 同实例重连按本地日志对账不重复执行，异实例接管明确中止旧执行。

## 参考文档

- [项目 README](../README.md) — 快速启动与本地运行
- [开发者手册](dev/README.md) — 开发环境、架构门禁、测试与文档规范
- [连接与能力架构](connection-and-capabilities.md) — 跨角色长连接协议、授权与能力协商
- [部署与运行](operations/deployment.md) — 构建打包、生产部署与数据库维护
- [Environment Daemon 安装与运行](operations/environment-daemon.md) — 宿主机守护进程安装、绑定、更新与排错
- [Security Policy](../SECURITY.md) — 安全漏洞披露渠道
