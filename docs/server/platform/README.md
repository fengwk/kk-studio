# Platform

Platform 让不同应用共用账号、Agent、执行环境和文件。以协作空间（ChatSpace）里的一条消息为例：ChatSpace 提供成员和共享关系，平台据此检查谁能使用哪个 Agent、在哪个环境运行，再把消息交给 Harness 执行内核推进。

在 Server 的五层架构中，**整个 Platform 位于第三层**。本目录的 L3、L2、L1 只表示 [`platform-runtime`](../../../server/platform/runtime/pom.xml) **内部**的依赖层次，箭头指向被依赖的一方。

```mermaid
---
title: 平台分层
---
block-beta
  columns 1

  block:l3["L3 · Harness 适配与执行协调"]
    columns 4
    H1["内核适配"]:::info
    H2["执行协调"]:::info
    H3["人工交互"]:::info
    H4["子任务管理"]:::info
  end

  block:l2["L2 · 账号与资产服务"]
    columns 4
    D1["账号与认证"]
    D2["系统设置"]
    D3["配置同步"]
    D4["个人能力目录"]
    D5["受管环境"]
    D6["对象存储"]
    D7["插件宿主"]
    D8["临时上传"]
  end

  block:l1["L1 · 集群与通信基础"]
    columns 3
    I1["集群租约与 RPC"]:::ok
    I2["领域事件"]:::ok
    I3["双通道通知"]:::ok
    I4["持久化与发号"]:::ok
    I5["凭据更新"]:::ok
    I6["多语言消息"]:::ok
  end

  l3 --> l2
  l2 --> l1
  l3 --> l1
```

## L3 · Harness 适配与执行协调

Harness 决定对话分支（Thread）下一步应做什么。平台把命令和历史写入数据库，分发任务，接通模型、工具和宿主机，并把进展推给订阅者。平台还负责子任务、人工交互，以及浏览器与宿主机之间的数据授权和中继。会话既可使用已有宿主目录，也可由宿主管理工作区；后者按分支解析实际目录，而不是读取会话的共享目录。

**能看到会话、能发起回合、能继续原回合是三个不同的问题。** 例如，空间成员可以查看同一分支，但不能替另一位发起人审批工具；执行期 CLI 也按实际执行用户和目标空间检查业务权限，不因来自 Agent 或 Shell 而获得额外权限。发起回合要分别取得 Agent 和环境的使用权，撤销后重新共享不会让失权的旧回合继续。

- [回合从接纳到停止](l3-harness-platform.md)解释任务在哪个节点执行、断线后从哪里恢复、撤权后如何确认退出。
- [执行适配规格](l3-harness-platform-spec.md)列出 HTTP 接口、事务锁序、任务类型、传输限额与授权复核规则。

## L2 · 账号与资产服务

- [账号、系统设置与配置同步](l2-identity-settings.md)：登录决定操作者身份，部署设置限制网络访问和资源使用。导入和导出配置时，个人资产和管理员设置分开处理。
- [个人能力目录](l2-catalog.md)：Agent 由个人维护。Builtin Agent 由 Server 调用模型，Local Agent 由执行环境（Environment）上的原生程序运行。
- [受管环境](l2-environment.md)：环境卡片以部署 UUID 和环境号定位，连接租约指向当前持有 Daemon 连接的 Server 节点。独立模块 [`daemon-server`](../../../server/platform/daemon-server/pom.xml) 管理 Daemon 协议与连接会话。
- [对象存储](l2-storage.md)：正式文件按内容复用仍有引用的对象，通过文件读取凭据访问；Blob 号不是凭据。宿主 Temp 的上传回执与归档元数据由 `platform.temp` 维护，归档后由会话持有正式文件。
- [插件宿主](l2-plugin-host.md)：通过独立的 [`plugin-api`](../../../server/platform/plugin-api/pom.xml) 接入构建期插件，按用户隔离配置、凭据和实例。

平台定义查询空间关系的接口，由 ChatSpace 实现并保存空间数据。这样平台可以检查共享资格，无需依赖 `apps/*`。[仓库结构检查](../../../scripts/dev/verify/repository/check.mjs)禁止底层依赖上层，也禁止 Java 包之间形成循环。各域的 HTTP 入口处理鉴权、参数和响应转换，领域服务负责业务规则与事务。

## L1 · 集群与通信基础

Server 在取得数据库发号资格后才分配业务 ID；发号资格与跨节点路由租约独立。账号停用时，账号服务先提交账号和登录会话的变更。本机监听器安排后台任务停止失权执行，各节点收到数据库通知后复核本机连接与授权。通知可能丢失，路由和执行仍要独立检查资格。[集群与通信基础](l1-cluster-infra.md)说明发号、节点租约、节点间调用和两条通知路径。

## 平台数据模型

```mermaid
---
title: 领域实体
---
block-beta
  columns 1
  block:acct["账号与认证"]
    columns 2
    User["User"]:::info
    Login["LoginSession"]:::info
  end
  Setting["系统设置 · SystemSetting"]
  block:catalog["个人能力目录"]
    columns 3
    Provider["Provider"]
    Model["Model / Group"]
    Agent["Agent"]
  end
  block:plugin["插件宿主"]
    columns 2
    Config["PluginConfiguration"]
    Credential["PluginCredential"]
  end
  block:store["对象存储"]
    columns 2
    Blob["Blob"]
    Upload["Upload"]
  end
  block:connections["受管环境与集群"]
    columns 3
    Env["Environment"]:::ok
    Conn["EnvironmentConnection"]:::ok
    Cluster["ClusterNode"]:::ok
  end
```

PostgreSQL 保存业务记录、执行进度和有期限的租约。连接句柄和并发槽位留在节点内存中，宿主上的进程是否退出还要看退出证据。各层的写入归属、字段和索引见 [Platform 数据模型](data-model.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
