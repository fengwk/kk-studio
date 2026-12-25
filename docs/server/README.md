# Server

[Server](../../server/pom.xml) 是 KK Studio 的 Java 服务端。浏览器提交消息后，Server 先确认发起人有权使用这个空间、Agent 和执行环境，把输入和待办任务一起保存，再由后台推进对话。用户关闭页面，不会删除这份工作记录。

图中从上到下表示**代码依赖方向**。上层可直接使用允许的下层模块。它们随同一份应用部署，并非五个需要依次调用的网络服务。

```mermaid
---
title: 五层架构
---
block-beta
  columns 1

  L5["L5 · Web 接入与装配（web）"]:::info

  block:l4["L4 · 产品应用与插件"]
    columns 4
    CS["chat-space"]
    IDE["ide"]
    Canvas["canvas"]
    Plugins["plugins"]
  end

  block:l3["L3 · Platform 平台服务"]
    columns 3
    PlatRT["platform-runtime"]
    DaemonSrv["daemon-server"]
    PluginAPI["plugin-api"]
  end

  block:l2["L2 · Harness 执行内核"]
    columns 2
    Builtin["agent-builtin"]
    Local["agent-local"]
    HRT["harness-runtime"]:2
    Env["harness-environment"]
    Model["harness-model"]
  end

  block:l1["L1 · 共享基础模块"]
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

## L5 · Web 接入与装配

**Web**（[`server/web`](../../server/web/pom.xml) · [网络入口与生命周期](web/README.md)）：启动时组装应用和插件。运行时区分主站和独立 IDE 站点，校验请求来源、登录身份和输入格式，处理错误响应。浏览器、Daemon 和其他 Server 节点各有长连接入口。

发行包包含预先构建的前端与 IDE 静态资源，普通 Maven 构建不启动 Node。停机时先停止接收新任务，再等待已有执行结束或移交。

## L4 · 产品应用与插件

- **ChatSpace**（[`server/apps/chat-space`](../../server/apps/chat-space/pom.xml) · [成员、共享与目录](chat-space/README.md)）：决定会话和画布放在哪里、哪些成员能借用个人资产，也负责按排期发起回合。
- **Canvas**（[`server/apps/canvas`](../../server/apps/canvas/pom.xml) · [画布编辑与函数运行](canvas/README.md)）：维护画布内容与版本，保留函数运行需要的资源，处理外部任务结果不明的情况。
- **IDE**（[`server/apps/ide`](../../server/apps/ide/pom.xml) · [编辑器视图与隔离](ide/README.md)）：把浏览器视图绑定到宿主机上的编辑器，管理访问权限、跨节点转发和回收。
- **Plugins**（[`server/plugins`](../../server/plugins/pom.xml) · [内置插件](plugins.md)）：向 Agent 提供可调用的工具，或向画布提供函数。发行包包含哪些插件由 Web 模块的运行时依赖决定。

产品之间只有 ChatSpace 直接依赖 Canvas 运行时；插件只通过公开的 `canvas-spi` 契约贡献画布函数，不依赖 Platform Runtime 或 Harness Runtime。例如，删除画布时，ChatSpace 管目录项，Canvas 检查能否删除并释放画布资源。两者在同一事务中完成，避免只删掉一边。

## L3 · Platform 平台服务

- **Platform Runtime**（[`server/platform/runtime`](../../server/platform/runtime/pom.xml) · [账号、资产与执行协调](platform/README.md)）：检查权限，保存执行进度，分发后台任务，定位连接目标机器的节点。它还负责数据通道授权、直连协商和中继。
- **Daemon Server**（[`server/platform/daemon-server`](../../server/platform/daemon-server/pom.xml)）：处理 Daemon 注册、能力版本协商和控制消息收发。是否签发授权由 Platform Runtime 决定。
- **Plugin API**（[`server/platform/plugin-api`](../../server/platform/plugin-api/pom.xml) · [插件接口](platform-plugin-api.md)）：定义插件如何注册、取得用户配置、访问凭据和处理资源。

Platform 需要知道用户是否仍是空间成员，但不能反向依赖 ChatSpace。为此，Platform 定义查询空间关系的接口（SPI），ChatSpace 提供实现，Web 把两者装配起来。这样成员关系只由 ChatSpace 维护。

## L2 · Harness 执行内核

**Harness**（[`server/harness`](../../server/harness/pom.xml) · [回合与执行驱动](harness/README.md)）：根据历史和待处理命令，决定下一步是请求模型、执行工具、等待审批还是结束。Builtin 驱动控制模型与工具循环，Local 驱动跟踪宿主机上的原生程序。

内核不需要知道历史存在哪个数据库里。它通过接口读写进度，Platform 提供 PostgreSQL 实现。需要等待模型、宿主机或对象存储时，先结束数据库事务；写回前再检查任务是否仍由当前执行者持有。

## L1 · 共享基础模块

- **Work**（[`server/work`](../../server/work/pom.xml) · [任务认领与恢复](work.md)）：用一张持久化任务表合并唤醒请求，通过限时租约分配工作。
- **Schema**（[`server/schema`](../../server/schema/pom.xml) · [数据表与写入归属](schema.md)）：提供 PostgreSQL 初始化基线，每张表的写入职责归一个模块。
- **Common**（[`server/common`](../../server/common/pom.xml) · [公共格式与校验](common.md)）：统一错误、JSON、资源引用和输入校验。
- **Mux**（[`server/mux`](../../server/mux/pom.xml)）：在同一连接上传输多条独立逻辑流，提供 Java 端协议实现。

## 多节点协作与任务接管

各节点运行相同的发行包，共享 PostgreSQL 和对象存储。比如浏览器连在 A，Daemon 连在 B：A 可以接纳请求，必须在该环境执行的任务由持有有效连接租约的 B 认领。需要跨节点取数据时，A 与 B 通过 `/ws/cluster` 直接通信。

数据库记录任务进度，节点内存持有活连接。B 失联后，其他节点能重读记录，但需要 Daemon 重新连接，才能继续处理依赖该环境的工作。权限变化也要重新核对，不能仅凭先前签发过授权就继续执行。

---

上级：[系统设计](../system-design.md)
