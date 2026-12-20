# Canvas

画布（Canvas）是协作空间里组织文本和媒体的地方。例如，把一段提示词放在资源节点里，让函数节点（Function）引用它。成员主动运行函数时，Server 调用插件，把成功生成的结果放回函数节点，供其他节点引用。画布本身无需绑定执行环境或工作目录。

```mermaid
---
title: 模块分层
---
block-beta
  columns 1
  block:rt["apps/canvas/runtime（应用与运行时）"]
    columns 3
    Graph["图模型与命令规划"]:::info
    Guard["资源保护与删除"]:::info
    Run["函数运行调度"]:::info
    Revoke["授权复核与撤权"]:::info
    HTTP["HTTP 接口"]:::info
    PG["PostgreSQL 持久化"]:::info
    Notify["变更通知"]:::info
  end
  SPI["apps/canvas/spi<br>函数定义与执行接口"]:::ok
  block:infra["下层依赖"]
    columns 4
    Plat["Platform"]:::ok
    PlgAPI["Plugin API"]:::ok
    Wrk["Work"]:::ok
    Sch["Schema"]:::ok
  end
  rt --> SPI
  rt --> infra
```

[画布运行时](../../../server/apps/canvas/runtime/pom.xml)负责内容编辑、持久化、任务调度、变更通知与 HTTP 接口，由 Web 在启动时装配。

## 画布编辑与函数运行

```mermaid
---
title: 画布运行
---
flowchart TD
  N["资源节点 · 提示词"] -->|"作为输入"| F["函数节点 · 生成图片"]
  F -->|"成员发起运行"| R["画布运行时"]:::info
  R -->|"保存输入快照，安排任务"| T["后台调用插件"]
  T -->|"成功"| O["图片写回函数节点"]:::ok
```

### 图模型、原子命令与资源保护

每张画布有自己的版本号（`revision`）。节点按槽位保存资源，分组组织节点，引用指向同一画布中的资源槽位。要删除仍被引用的节点，可以把解除引用和删除放在同一批命令中，一起成功或一起被拒绝。

[图模型与命令机制](graph-and-commands.md) 说明多人编辑冲突、资源下载授权、删除顺序和版本通知。

### 函数运行调度与事件撤权

每次运行记录发起人、函数定义和输入快照。后台独立复核授权，在事务外调用插件。若外部服务可能已接单但结果不明，画布保留资源并等待人工核查，避免重复提交。谁能继续查询、谁能确认结束，见 [函数运行时与调度](function-runtime.md)。

## 画布函数扩展接口

[画布扩展接口](../../../server/apps/canvas/spi/pom.xml)（SPI）定义函数适配器、参数 Schema、输出槽位、运行计划和执行上下文。画布运行时和插件都依赖这套接口，插件无需访问画布的数据库表。

命令与冲突枚举、Schema 限额、HTTP 路由、运行参数与测试入口见 [Canvas 规格契约](spec.md)。

## 关键架构约束

- **单向依赖**：运行时使用 Platform 的账号、存储和插件服务，使用 Work 调度任务。Platform 不依赖 Canvas，Canvas SPI 也不依赖 Platform。
- **保护运行中的资源**：运行处于 `READY` / `RUNNING` / `UNKNOWN` 时，不能改该节点的资源或函数、删该节点或整张画布。保护记录（pin）保留本次运行所需的输入和已保存的输出。
- **恢复不重提**：已确认提交的任务和人工恢复的 `UNKNOWN` 任务只查询原任务。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
