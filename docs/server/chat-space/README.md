# 协作空间（ChatSpace）

协作空间（ChatSpace）把成员、共享资源、会话目录和定时排期组织在一起。你可以独自使用一个空间，也可以和团队共用。成员加入空间后就能看到其中已有的会话。

**能看到会话，不一定能接着执行。** 例如，同事用自己的环境创建了会话。你想在同一目录继续工作，需要他把执行环境（Environment）共享到空间，再由你选择一个可用的智能体（Agent）。

```mermaid
---
title: 空间关系
---
flowchart TD
  U["用户"] -->|"加入"| S["协作空间"]:::info
  U -->|"拥有"| A["Agent 和执行环境"]
  A -.->|"按需共享"| S
  S --> D["分组与会话放置"]
  S --> P["定时排期"]
  D -->|"指向"| R["会话"]
  P -->|"记录提交结果"| T["排期运行"]
```

## 成员角色与资产使用权

首次打开工作台会获得不可归档的默认空间。团队可以另建普通空间，由空间所有者（`OWNER`）邀请成员、管理角色和归档。普通成员（`MEMBER`）也能整理目录并共享自己的资产。共享只授予使用权，空间所有者不能替成员共享个人资产。

[空间、成员与资产共享](membership-and-sharing.md)说明如何邀请或移出成员、怎样收回共享，以及其他成员能看到哪些信息。

## 目录管理、分支与会话复制

空间目录按分组（Group）组织会话（Session）。普通目录中的会话只放在一个空间的根目录或一个分组下。移动会话只改变目录位置，不改变对话历史、绑定环境和工作目录。移入垃圾箱会隐藏会话；只有空间 `OWNER` 能查看垃圾箱、恢复或确认永久删除。

| 使用场景 | 操作与结果 |
| --- | --- |
| 开始一段新对话 | 新建会话（Session），选择可用的 Agent 和已就绪的执行环境，再选择托管工作区或指定已有目录 |
| 从历史中的某次回复试另一种方案 | 新建分支（Branch）。同一会话内的对话分支（Thread）沿用原环境；托管模式下各有独立目录，已有目录模式下共用文件 |
| 复制已有对话，在另一处继续 | 用 Fork 复制到新会话，重新指定环境和目录。复制的是历史，不会替你复制宿主机文件 |

[目录树与资源管理](directory-and-resources.md)说明多人编辑、创建预约、垃圾箱、工作区合并与重建，以及如何在执行中操作目录或委派给同空间的其他分支。

## 排期触发与权限变更

例如每天巡检代码，可以每次新建会话、续聊或开公开分支。排期按创建者的权限提交。空间归档或相关账号停用期间的触发点会跳过；因移出成员、撤回共享或删除资产而失权的排期会关闭，恢复权限也不会自动重启。详见[定时排期与补偿调度](schedules.md)。

归档保留成员资格。成员仍可查历史、向活跃空间 Fork，按原权限停止运行。被移出的成员则失去访问权。执行期 CLI 按发起执行的实际用户及当前有效空间授权，不会继承 Agent 所有者的权限。浏览器收到刷新通知不代表远端执行已停止，具体检查时机见[访问准入与事件撤权](access-and-revocation.md)。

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
      Placement["会话放置"]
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
    space
  end
  boundary --> mid
  mid --> deps
```

ChatSpace 保存成员、共享、会话放置、创建预约、工作区操作、委派派发与排期记录。平台（Platform）提供账号和资产信息，通过 ChatSpace 实现的关系查询接口检查使用资格。执行内核（Harness）管理会话、对话历史和执行。例如工作台展示一个会话时，所在分组来自 ChatSpace，标题和公开分支来自 Harness。表间引用和唯一约束见 [ChatSpace 数据模型](data-model.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
