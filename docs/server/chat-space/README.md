# ChatSpace

ChatSpace 是 KK Studio 工作台的多成员协作容器，负责组织协作空间、成员权限、资产共享、左侧目录树以及定时任务；资源本身的执行与存储由下层领域模块承担。

## 领域实体模型

ChatSpace 以**空间（`ChatSpace`）**为协作边界，内部围绕协作边界、目录树与定时排期三组实体建模，并通过引用管理下层资产与内容资源：

```mermaid
---
title: ChatSpace 领域实体
---
block-beta
  columns 1

  block:boundary["协作边界"]
    columns 3
    ChatSpace["ChatSpace"]:::info
    Member["Member"]:::info
    Share["AssetShare"]:::info
  end

  block:mid["空间内容与排期"]
    columns 2
    block:tree["目录树"]
      columns 2
      Group["Group"]
      Item["Item"]
    end
    block:sched["定时排期"]
      columns 2
      Schedule["Schedule"]
      ScheduleRun["ScheduleRun"]
    end
  end

  block:deps["下层引用实体"]
    columns 3
    User["User"]:::ok
    Env["Environment"]:::ok
    Agent["Agent"]:::ok
    Session["Session"]:::ok
    Thread["Thread"]:::ok
    Canvas["CanvasDocument"]:::ok
  end

  boundary --> mid
  mid --> deps
```

- **统一资源抽象（`Item`）**：空间目录树将 `Session`（Harness 会话）与 `CanvasDocument`（Canvas 画布）统一抽象为目录资源项（`Item`），共用同一套分组归属、同级排序与移动语义；`Session` 类型资源项同时绑定创建时确定的执行环境与工作目录。
- **单向依赖与事件解耦**：ChatSpace 单向依赖 Platform、Harness 与 Canvas，并订阅下层领域事件自主完成空间侧清理；空间访问准入由只读策略边界与窄 SPI 提供，不通过跨层大锁反向绑定下层写事务。

核心库表结构、延迟唯一约束与外键联动见 [ChatSpace 数据模型](data-model.md)。

## 模块职责边界

| 层次 / 模块 | 拥有与负责 | 边界交接 |
| --- | --- | --- |
| **ChatSpace**（本模块） | 协作空间、成员角色、资产共享、目录分组、资源项放置、定时排期与空间侧事件清理 | 向工作台提供协作与目录能力；单向调用下层并响应领域事件 |
| **Platform** | 账号体系、个人资产（`Environment` / `Agent`）归属与可用状态、对象存储与集群基础 | 向 ChatSpace 提供账号与资产能力，状态变更时发出领域事件 |
| **Harness** | `Session`、`Thread`、对话历史树（含 `Branch` 与 `Fork` 原生能力）与回合执行 | 由 ChatSpace 触发创建、分支、复制与深删，结果以 `Item` 挂载到空间目录 |
| **Canvas** | `CanvasDocument`、画布节点与 Function 运行生命周期 | 由 ChatSpace 触发创建、改名与深删，文档以 `Item` 挂载到空间目录 |

## 核心子域划分

### 空间、成员与资产共享

每个启用账号首次进入工作台时拥有常驻活跃的默认空间；普通空间支持归档（只读，写入返回 `409 SPACE_ARCHIVED`，仅允许取消归档与停止在途运行）与无损恢复。管理权限严格由成员角色（`OWNER` / `MEMBER`）决定，空间始终保留至少一名 `OWNER`。成员可将自有可用 `Environment` 或 `Agent` 共享给所在空间，资产所有权不变。

生命周期、角色边界、共享投影与接口契约见 [空间、成员与资产共享](membership-and-sharing.md)。

### 目录树与资源管理

同一空间内维护可嵌套且无环的分组（`Group`）与统一资源项（`Item`），同级先排分组再排资源项；整理目录仅更新位置关系，保持底层 `Session` 与 `CanvasDocument` 的身份及绑定环境稳定。支持在空间内新建、分支、复制（Fork）、深删资源及浏览宿主机目录与执行期空间巡检。

排序、防环、Session/Canvas 管理与目录巡检见 [目录树与资源管理](directory-and-resources.md)。

### 定时排期与补偿调度

排期按创建者身份在指定 IANA 时区触发，支持新建会话、续聊与公开分支三类目标，并区分可逆暂停（空间归档、账号停用只卸下 `durable_work` 闹钟、保留 `enabled`）与不可逆失权暂停（移出成员、取消共享、资产删除将 `enabled` 置 `false`）。

触发规则、时区补偿、去重与运行历史见 [定时排期与补偿调度](schedules.md)。

### 访问准入与事件撤权

所有空间写操作只锁本空间所需对象，远端环境探测在锁外完成、入锁后复核资格；成员移出与取消共享在本层短事务内提交并发布访问事件，账号停用或资产失效由各层监听领域事件在独立短事务中异步停止关联任务，账号恢复时自动重装有效排期闹钟。

准入策略、单空间锁序与事件撤权传播见 [访问准入与事件撤权](access-and-revocation.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
