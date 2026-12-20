# 协作空间（ChatSpace）

加入空间后，你能看到团队的会话和画布。**能看到会话，不一定能接着执行。** 例如，同事用自己的环境创建了会话。你想在同一目录继续工作，还需要他把环境共享到空间，并选择一个你能使用的 Agent。

```mermaid
---
title: 空间关系
---
flowchart TD
  U["用户"] -->|"加入"| S["协作空间"]:::info
  U -->|"拥有"| A["Agent 和执行环境"]
  A -.->|"按需共享"| S
  S --> D["分组与目录项"]
  S --> P["定时排期"]
  D -->|"指向"| R["会话或画布"]
  P -->|"记录提交结果"| T["排期运行"]
```

## 成员角色与资产使用权

首次打开工作台会获得不可归档的默认空间。团队可以另建普通空间，由空间所有者（`OWNER`）邀请成员、管理角色和归档。普通成员（`MEMBER`）也能共享自己的资产。共享只授予使用权，空间所有者不能替成员共享个人资产。

[空间、成员与资产共享](membership-and-sharing.md)说明如何邀请或移出成员、怎样收回共享，以及其他成员能看到哪些信息。

## 目录管理、分支与会话复制

空间目录中的分组（Group）和目录项（Item）只记录内容的位置。会话和画布各有自己的数据，移动目录项不改变内容。

| 使用场景 | 操作与结果 |
| --- | --- |
| 开始一段新对话 | 新建会话（Session），选择可用的 Agent、已就绪的执行环境和该机器上的绝对工作目录 |
| 从历史中的某次回复试另一种方案 | 新建分支（Branch）。同一会话内的对话分支（Thread）可以各自继续，但共用原环境和工作目录 |
| 复制已有对话，在另一处继续 | 用 Fork 复制到新会话，重新指定环境和目录。复制的是历史，不会替你复制宿主机文件 |
| 组织文本、图片或视频 | 新建画布（Canvas），无需绑定执行环境或工作目录 |

[目录树与资源管理](directory-and-resources.md)列出操作条件、复制范围、并发冲突和删除规则。

## 排期触发与权限变更

例如每天巡检代码，可以每次新建会话、续聊或开公开分支。排期按创建者的权限提交。空间归档或相关账号停用期间的触发点会跳过；因移出成员、撤回共享或删除资产而失权的排期会关闭，恢复权限也不会自动重启。详见[定时排期与补偿调度](schedules.md)。

归档保留成员资格。成员仍可查历史、向活跃空间 Fork，按原权限停止运行或核查结果不明的画布任务。被移出的成员则失去访问权。浏览器收到刷新通知不代表远端执行已停止，具体检查时机见[访问准入与事件撤权](access-and-revocation.md)。

## 领域实体与数据归属

```mermaid
---
title: 领域实体
---
block-beta
  columns 1
  block:boundary["协作空间与成员"]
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
  block:deps["引用其他模块的实体"]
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

ChatSpace 保存成员、共享、目录、排期及提交记录。Platform 提供账号和资产信息，并通过 ChatSpace 提供的关系查询接口检查使用资格。Harness 管对话历史和执行，Canvas 管画布内容与函数运行。表间引用和唯一约束见 [ChatSpace 数据模型](data-model.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
