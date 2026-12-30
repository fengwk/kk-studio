# Server

[Server](../../server/pom.xml) 是 KK Studio 的 Java 服务端。浏览器提交消息后，Server 先确认发起人有权使用这个空间、Agent 和执行环境，把输入和待办任务一起保存，再由后台推进对话。用户关闭页面，不会删除这份工作记录。

改一条请求，先找负责业务的模块，再沿接口找到保存状态的模块。图中从上到下表示**允许的代码依赖方向**，不是网络调用顺序。五层随同一份应用部署，上层可直接使用允许的下层模块。

```mermaid
---
title: 五层架构
---
block-beta
  columns 1

  L5["L5 · Web 接入与装配（web）"]:::info

  block:l4["L4 · 产品应用与插件"]
    columns 3
    CS["chat-space"]
    IDE["ide"]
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

例如，Web 组装了整个应用，但提交回合的控制器在 Platform。Harness 决定何时登记任务，却不负责写任务表。

## 从提交到后台执行

以浏览器在已有对话分支（Thread）上发起新回合（Turn）为例。为什么宿主机准备成功，用户仍可能拿不到接纳回执？

```mermaid
---
title: 回合接纳
---
flowchart TD
  A[事务一：核对授权与请求] --> B{已接纳的重放？}
  B -->|是| R[返回回执]
  B -->|否| C[事务外：按需准备宿主环境]
  C --> D[事务二：复核授权和配置]
  D -->|通过| E[提交命令、分支更新与待办]
  D -->|不通过| F[拒绝接纳]
  E --> R
  E --> G[后台认领并推进分支]
```

两次事务之间，Agent 配置可能发生变化。只有接纳事务提交后，新命令才交给后台；回执说明请求已接纳，不表示模型已经回答。

1. **找入口**：`POST /api/harness/threads/{threadId}/turns` 进入 [`HarnessTurnController`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnController.java)。沿 [`HarnessTurnSubmissionService`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnSubmissionService.java) 的 `submit` 进入 `start`。带 `controlId` 的追加输入走另一条路径。
2. **找事务**：[`TurnAdmission`](../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/TurnAdmission.java) 核对幂等键对应的提交人和请求摘要。新输入由 [`ThreadInputs.accept`](../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/ThreadInputs.java) 在同一事务内插入命令、更新分支并请求 `THREAD` 待办。前两项由 Platform 写入，最后一项由 Work 写入。
3. **找回归**：[`HarnessTurnSubmissionServiceTest`](../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnSubmissionServiceTest.java) 验证宿主离线时不会继续接纳、准备后配置变化会被拒绝、匹配的重放无需再准备宿主。若已有回执却不见进度，沿下方 Platform 的任务分发和 Work 的认领条件继续查。

## L5 · Web 接入与装配

**Web**（[`server/web`](../../server/web/pom.xml) · [网络入口与生命周期](web/README.md)）：启动时组装应用和插件。运行时区分主站和独立 IDE 站点，校验请求来源、登录身份和输入格式，处理错误响应。浏览器通过 `/ws/client` 订阅进度，Daemon 通过 `/ws/daemon` 建立控制连接。

发行包包含预先构建的前端与 IDE 静态资源，普通 Maven 构建不启动 Node。停机时先停止接收新任务，再等待已有执行结束或移交。

## L4 · 产品应用与插件

- **ChatSpace**（[`server/apps/chat-space`](../../server/apps/chat-space/pom.xml) · [成员、共享与目录](chat-space/README.md)）：管理成员角色、资产共享和会话目录，按定时任务发起回合。成员离开时撤销其共享，并停用依赖该成员资格或共享的定时任务。
- **IDE**（[`server/apps/ide`](../../server/apps/ide/pom.xml) · [编辑器视图与隔离](ide/README.md)）：把浏览器视图绑定到宿主机上的编辑器，管理访问权限、跨节点转发和回收。
- **Plugins**（[`server/plugins`](../../server/plugins/pom.xml) · [内置插件](plugins.md)）：向 Agent 提供可调用的工具。发行包包含哪些插件由 Web 模块的运行时依赖决定。

插件通过 Plugin API 接入，不依赖 Platform Runtime 或 Harness Runtime。

## L3 · Platform 平台服务

- **Platform Runtime**（[`server/platform/runtime`](../../server/platform/runtime/pom.xml) · [账号、资产与执行协调](platform/README.md)）：管理账号、个人配置导入导出、模型与 Agent 目录、插件凭据、执行环境和附件存储。执行时检查权限，保存进度，分发后台任务，定位连接目标机器的节点，负责数据通道授权、直连协商和中继。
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
