# Harness

用户发来「把 README 的启动命令改对」，[Harness](../../../server/harness/pom.xml) 负责把消息交给所选 Agent，记录执行过程并处理停止。先从[消息入口](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnController.java)看回执：拿到 `controlId` 只表示输入已接纳。要确认文件是否改好，沿同一分支查看工具结果，必要时在该分支的工作目录核对文件。

图中箭头表示主要代码依赖，不是请求顺序。

```mermaid
---
title: 驱动依赖
---
flowchart TD
  B[内置驱动] --> R[运行时与驱动接口]
  L[本地驱动] --> R
  B --> M[模型协议]
  R --> M
  R --> E[环境协议]
  M --> C[公共类型]
  E --> C
```

## 逐层职责

Platform 接入请求、按发起人的当前资格复核访问权，提供持久化和后台调度。内核知道[执行身份](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/history/TurnIdentity.java)中的发起人、空间、Agent 及所有者、委派链和可选执行位置，但不接收登录账号主体、部署身份或宿主命令行凭据，也不自行判断空间成员资格。

### 执行驱动层

两种驱动都实现 `AgentDriver`。[驱动注册表](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/driver/DriverRegistry.java) 按接纳输入时冻结的 `agent.driverId` 选择实现，未安装则拒绝，不按文件所在机器猜测。

- **Builtin Agent**（[`server/harness/agent-builtin`](../../../server/harness/agent-builtin/pom.xml) · [模型调用与重试](builtin-agent.md)）：需要 Server 选择模型、控制工具权限和执行顺序时用它。Server 把读文件的结果交回模型，再按模型请求安排修改。宿主机文件仍由执行环境（Environment）的 Daemon 读写。
- **Local Agent**（[`server/harness/agent-local`](../../../server/harness/agent-local/pom.xml) · [原生会话与断线对账](local-agent.md)）：需要沿用 Environment 上的原生 Agent 程序及其工具循环时用它。Daemon 托管程序，Server 接收事件、转交插话与回答，并核对进程是否退出。

### 运行时内核层

**Harness Runtime**（[`server/harness/runtime`](../../../server/harness/runtime/pom.xml) · [回合、分支与恢复](runtime.md)）：先接纳消息，后台按分支串行推进，驱动交回结果后再判断是否继续。

会话（Session）保存一棵历史树，对话分支（Thread）指向其中一个节点（Entry）。一次用户请求可以触发多个回合（Turn）。Builtin 每个模型回合安排一次模型调用，随后处理该响应发起的零到多个工具调用，续写另开回合。Local 按原生模型步骤投影历史；启动和退出单独对账。从已结束的回合处另开分支，可以换一种改法继续讨论；内核负责分叉历史，工作目录（cwd）由上层按工作区模式分配。

Builtin 模型用相对路径调用内置 `edit` 时，Runtime 按执行身份中的工作目录解析路径。工作目录随工具绑定保存，Platform 不再查询当前目录。权限检查、审批、同文件串行判断和 Daemon 执行都使用同一份绝对路径，避免批准和写入指向不同位置。历史仍保留模型的原始调用。

分支显示等待，不一定是在等人。审批期间工具调用仍在进行；只剩子任务、后台命令或原生程序的后台工作时，分支才可能进入等待状态。停止请求被接受也不代表宿主进程已退出。若状态为 `EXIT_PENDING`，先查后台工作和[退出记录](runtime.md#物理退出账本)，不要把最后一条回复当作退出证明。

要核对能改哪些路径、批准后如何发现文件已变，见[内置工具与异步委派](builtin-tools.md)。

### 外部协议接口层

- **Harness Model**（[`server/harness/model`](../../../server/harness/model/pom.xml) · [模型协议、回放与计价](model.md)）：用 JDK HTTP 客户端访问模型服务，解析流式响应并统一错误分类。
- **Harness Environment**（[`server/harness/environment`](../../../server/harness/environment/pom.xml) · [环境能力、传输与限额](environment.md)）：定义 Server 能向 Daemon 请求哪些操作、参数如何校验，以及断线后怎样区分执行结果和退出回执。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
