# Harness

Server 中的 [Harness](../../../server/harness/pom.xml) 负责对话执行：记录对话历史、调度 Agent 执行，并在中断后判断哪些工作能继续。Platform 负责接入请求、复核用户和执行权限、保存状态和分发后台任务。Harness 接收冻结的领域身份与执行位置，不依赖平台账号主体、部署标识或宿主 CLI 凭据。

```mermaid
---
title: Harness 模块分层
---
block-beta
  columns 1

  block:drivers["执行驱动层"]
    columns 2
    Builtin["agent-builtin"]:::info
    Local["agent-local"]:::info
  end

  RT["harness-runtime"]

  block:ports["外部协议契约"]
    columns 2
    Model["harness-model"]
    Env["harness-environment"]
  end

  Common["common"]:::ok

  drivers --> RT
  RT --> ports
  ports --> Common
```

## 逐层职责

先选谁控制模型和工具，再看两种驱动共用的对话记录与停止机制。图中箭头表示模块依赖。

### 执行驱动层

两种驱动都实现 `AgentDriver`。区别在于由谁决定下一步，不能只看文件改在哪台机器上。

- **Builtin Agent**（[`server/harness/agent-builtin`](../../../server/harness/agent-builtin/pom.xml) · [模型调用与重试](builtin-agent.md)）：需要 Server 选择模型、控制工具权限和执行顺序时用它。Server 把读文件的结果交回模型，再按模型请求安排修改。宿主机文件仍由执行环境（Environment）的 Daemon 读写。
- **Local Agent**（[`server/harness/agent-local`](../../../server/harness/agent-local/pom.xml) · [原生会话与断线对账](local-agent.md)）：需要沿用 Environment 上的原生 Agent 程序及其工具循环时用它。Daemon 托管程序，Server 接收事件、转交插话与回答，并核对进程是否退出。

### 运行时内核层

**Harness Runtime**（[`server/harness/runtime`](../../../server/harness/runtime/pom.xml) · [回合、分支与恢复](runtime.md)）：会话（Session）保存一棵历史树，对话分支（Thread）指向其中一个节点（Entry）。一次用户请求可以触发多个回合（Turn）。Builtin 每个模型回合安排一次模型调用，随后处理该响应发起的零到多个工具调用，续写另开回合。Local 按原生模型步骤投影历史；启动和退出单独对账。从已结束的回合处另开分支，可以换一种改法继续讨论；内核负责分叉历史，工作目录（cwd）由上层按工作区模式分配。

例如，模型用相对路径请求修改项目说明时，Runtime 按回合开始时确定的工作目录解析路径。工作目录随工具绑定保存，Platform 不再查询当前目录。权限检查、审批、同文件串行判断和 Daemon 执行都使用同一份绝对路径，避免批准和写入指向不同位置。历史仍保留模型的原始调用。

分支显示等待，不一定是在等人。审批期间工具调用仍在进行；只剩子任务、后台命令或原生程序的后台工作时，分支才可能进入等待状态。停止请求被接受也不代表宿主进程已退出。

要核对能改哪些路径、批准后如何发现文件已变，见[内置工具与异步委派](builtin-tools.md)。

### 外部协议接口层

- **Harness Model**（[`server/harness/model`](../../../server/harness/model/pom.xml) · [模型协议、回放与计价](model.md)）：用 JDK HTTP 客户端访问模型服务，解析流式响应并统一错误分类。
- **Harness Environment**（[`server/harness/environment`](../../../server/harness/environment/pom.xml) · [环境能力、传输与限额](environment.md)）：定义 Server 能向 Daemon 请求哪些操作、参数如何校验，以及断线后怎样区分执行结果和退出回执。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
