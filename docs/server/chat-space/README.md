# 协作空间（ChatSpace）

你在工作台选了空间、分组、智能体（Agent）和执行环境（Environment），创建了一个会话（Session）。同事加入空间后能看到它，却不一定能继续对话。**成员资格决定会话是否可见，资产使用权决定能否在原环境工作。** 分组只整理目录，不划分权限。

下面的箭头表示创建会话时各模块向谁请求服务。空间中的一条「会话放置」记录把执行内核里的会话关联到分组、环境和工作区模式。

```mermaid
---
title: 创建职责
---
flowchart TD
  Web[工作台] -->|创建会话| Space[协作空间]
  Space -->|核对使用权| Platform[平台准入]
  Platform -->|查询成员与共享| Relations[空间关系查询]
  Space -->|检查或准备目录| Host[宿主服务]
  Space -->|创建会话和分支| Harness[执行内核]
```

平台（Platform）掌握账号和资产信息，空间模块实现关系查询。宿主机上的 Daemon 在数据库事务外处理目录；最终接纳时，会话放置与执行内核（Harness）的会话一起提交。工作台读目录时，分组来自空间，标题和公开对话分支（Thread）来自内核。

## 成员角色与资产使用权

首次打开工作台会获得不可归档的默认空间。团队可以另建普通空间，由空间所有者（`OWNER`）邀请成员、管理角色和归档。普通成员（`MEMBER`）也能整理目录并共享自己的资产。共享只授予使用权，空间所有者不能替成员共享个人资产。

要让同事继续刚才的会话，把环境共享到该空间，再由同事选择可用且与环境匹配的 Agent。是否也要共享原 Agent，取决于同事是否需要使用它。见[空间、成员与资产共享](membership-and-sharing.md)。

## 目录管理、分支与会话复制

先决定是否保留对话历史，再决定文件是否共用：

| 使用场景 | 操作与结果 |
| --- | --- |
| 开始一段新对话 | 新建会话，选择可用的 Agent 和已就绪的执行环境，再选择托管工作区或指定已有目录 |
| 从历史中的某次回复试另一种方案 | 新建分支（Branch）。同一会话内的公开分支沿用原环境；托管模式下各有独立目录，已有目录模式下共用文件 |
| 复制已有对话，在另一处继续 | 用 Fork 复制到新会话，重新指定环境和目录。复制的是历史，不会替你复制宿主机文件 |

如果只是整理目录，直接移动会话即可。普通目录中的会话只放在一个空间的根目录或一个分组下。移入垃圾箱会隐藏会话；只有空间 `OWNER` 能查看垃圾箱、恢复或确认永久删除。

[目录树与资源管理](directory-and-resources.md)说明创建预约、目录实时同步、多人编辑、垃圾箱、工作区合并与重建，以及执行中的目录操作和分支委派。

## 定时任务触发与权限变更

例如每天巡检代码，可以每次新建会话、续聊或开公开分支。定时任务按创建者的权限提交。空间归档或相关账号停用期间的触发点会跳过；因移出成员、撤回共享或删除资产而失权的定时任务会关闭，恢复权限也不会自动重启。详见[定时任务与补偿调度](schedules.md)。

归档保留成员资格。成员仍可查历史、向活跃空间 Fork，按原权限停止运行。被移出的成员则失去访问权。执行期命令行工具（CLI）按发起执行的实际用户及当前有效空间授权，不会继承 Agent 所有者的权限。浏览器收到刷新通知不代表远端执行已停止，具体检查时机见[访问准入与事件撤权](access-and-revocation.md)。

## 领域实体与数据归属

从 [ChatSpaceController](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/http/ChatSpaceController.java) 的 `POST /api/chat-spaces/{spaceId}/sessions` 进入 [ChatSpaceSessionCreation](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceSessionCreation.java)，跟踪预约目标、准备目录、接纳会话及可选首轮输入这三步。对照[空间集成测试](../../../server/apps/chat-space/src/test/java/fun/fengwk/kkstudio/chatspace/ChatSpacePostgresIntegrationTest.java)中的分组创建、跨空间 Fork 与共享撤回用例，检查哪些数据随事务一起改变。

ChatSpace 保存成员、共享、会话放置、创建预约、工作区操作、委派派发与定时任务记录。表间引用和唯一约束见 [ChatSpace 数据模型](data-model.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
