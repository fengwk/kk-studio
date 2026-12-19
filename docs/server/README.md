# Server

Server 是多节点无状态 Java 服务端（源码根目录 [`server/`](../../server/pom.xml)），所有节点运行相同的发行产物，通过共享状态数据库与节点间多路复用通道对外提供一致能力。内部严格按 **L5 → L4 → L3 → L2 → L1** 单向向下分层。

```mermaid
---
title: Server 五层架构
---
block-beta
  columns 1

  L5["L5 · Server 入口（web）"]:::info

  block:l4["L4 · 产品应用与插件"]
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

## 逐层职责

### L5 · Server 入口

负责整个 Server 的启动装配、网络请求与长连接安全接入以及滚动发布优雅停机排空，是唯一同时感知全部产品应用与构建期插件的装配模块；涉及的 Daemon 业务授权、环境路由与跨节点环境查询由 Platform Runtime 处理：

- **Web**（[`server/web`](../../server/web/pom.xml) · [文档](web/README.md)）：汇总组装 L4–L1 模块、构建期插件与外部传入的静态构建产物；提供主站与独立 IDE 源分流、Servlet/WebSocket/MVC 网络接入与安全校验（同源防 CSRF、登录角色校验、严格 JSON 与 RFC 9457 错误映射）、静态资源托管，以及 Client、Environment、Server 集群三类长连接入口；Daemon WebSocket 的 Noise 握手计时器留在入口。

### L4 · 产品应用与插件

面向具体协作场景的顶层产品能力与构建期扩展，仅向下依赖 Platform 与 Harness，产品之间除 ChatSpace 调度 Canvas 文档外互不依赖：

- **ChatSpace**（[`server/apps/chat-space`](../../server/apps/chat-space/pom.xml) · [文档](chat-space/README.md)）：协作空间与成员权限、个人资产共享、资源目录树（分组、会话、画布）及定时排期。
- **Canvas**（[`server/apps/canvas`](../../server/apps/canvas/pom.xml) · [文档](canvas/README.md)）：画布图模型、命令规划与资源保护，以及扩展函数 SPI 与后台运行调度。
- **IDE**（[`server/apps/ide`](../../server/apps/ide/pom.xml) · [文档](ide/README.md)）：托管 IDE 视图生命周期、独立 Origin 会话隔离、跨节点转发与端到端授权。
- **Plugins**（[`server/plugins`](../../server/plugins/pom.xml) · [文档](plugins.md)）：构建期内置插件，仅面向平台与画布纯 SPI 提供独立工具与扩展能力，在 `server/web/pom.xml` 中以 `runtime` scope 装配。

### L3 · Platform 平台层

Platform 提供平台服务与多节点通信，不依赖任何 `apps/*` 模块，向下适配 Harness 执行内核并对接 Environment。空间是平台协作范围：Platform 定义空间关系 SPI 并执行空间授权，ChatSpace 实现该 SPI 并负责空间数据存储。

- **Platform Runtime**（[`server/platform/runtime`](../../server/platform/runtime/pom.xml) · [文档](platform/README.md)）：内部按 L3（引擎适配、交互、子任务与执行协调；实现 Daemon 业务授权、P2P 信令、单跳中继及 Temp 发布和归档传输）→ L2（账号、系统设置、配置同步、个人目录、受管环境、对象存储、插件宿主；实现宿主准备、环境运行态与更新的节点间查询和路由及环境 RPC 处理器）→ L1（集群租约与 RPC 通信、领域事件、双通道通知、持久化工具、凭据更新、多语言）三层单向隔离。
- **Daemon Server**（[`server/platform/daemon-server`](../../server/platform/daemon-server/pom.xml)）：持有 Environment 控制协议（`.proto` 单源）、能力版本清单与 Mux 服务端，负责 Daemon 注册握手和协议会话；L3 负责授权决策与下发，Daemon Server 提供 Grant 控制协议与服务端传输，不承担集群路由或单跳中继。
- **Plugin API**（[`server/platform/plugin-api`](../../server/platform/plugin-api/pom.xml) · [文档](platform-plugin-api.md)）：构建期插件纯 SPI，定义身份、配置、凭据、资源访问与独立工具接口。

### L2 · Harness 执行内核

独立于数据库与 Web 框架的持久化 Agent 执行内核，专注于回合推进状态机、历史树与多协议模型抽象：

- **Harness**（[`server/harness`](../../server/harness/pom.xml) · [文档](harness/README.md)）：包含 `harness-runtime`（状态机、历史树、退出证据与压缩）、`agent-builtin`（Server 侧推理与工具循环）、`agent-local`（托管 Environment 原生 Agent 并对账恢复）、`harness-model`（多协议模型流式客户端与计价）与 `harness-environment`（能力目录与传输接口）。

### L1 · 基础共享层

全仓共享的零业务耦合基础协议、调度与结构定义，不依赖任何上层模块：

- **Common**（[`server/common`](../../server/common/pom.xml) · [文档](common.md)）：领域错误模型、严格 JSON 解析校验、资源引用 URI 编码与统一输入 Schema。
- **Work**（[`server/work`](../../server/work/pom.xml) · [文档](work.md)）：统一持久化任务队列（`durable_work`）与基于数据库时钟的租约认领引擎。
- **Schema**（[`server/schema`](../../server/schema/pom.xml) · [文档](schema.md)）：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定。
- **Mux Java 实现**（[`server/mux`](../../server/mux/pom.xml)）：双向多路复用与 Noise IK 线协议的 Java 侧实现，与 Client 和 Environment 共享同一跨角色线协议规格。

## 关键架构约束

- **单向依赖与窄 SPI**：严格遵循 `L5 → L4 → L3 → L2 → L1`，由仓库结构门禁强制拦截违规 POM 依赖与 Java 导入；下层需要上层只读事实或扩展能力时定义纯 SPI，由上层实现并在 L5 装配。
- **表归属独占**：数据库各表按模块严格划分写权，上层不绕过执行内核直写引擎表。
- **访问变更与资格复核**：账号停用和空间归档只更新本域状态，排期到期时自行判断能否执行。撤权事件在源事务提交后触发下游独立复核，停止失权任务。
- **事务与外部 I/O 隔离**：模型推理、Environment 能力调用与对象存储读写全部运行在数据库事务外；长等待状态持久化挂起并释放工作线程。
- **发行静态资源解耦**：Server 构建不直接运行 Node 或前端打包，发行 Fat JAR 由外部传入已编译的前端目录与受管 IDE 静态资源目录并在打包前强制校验存在。

---

上级：[系统设计](../system-design.md)
