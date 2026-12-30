# 空间、成员与资产共享

例如你创建会话时用了自己的环境和同事共享的 Agent。其他成员能看到空间里的会话，但要在该环境继续工作，你还得把环境共享到这个空间。取消共享会收回借用资格，保留会话和历史；你的自有使用权不变。

判断一次借用是否可行，先区分两种所有者：空间所有者（`OWNER`）管理成员，资产所有者决定是否共享。下面只判断使用权，不判断环境是否在线。

```mermaid
---
title: 资产选择
---
flowchart TD
  M[启用的空间成员] --> A{资产未删且<br>所有者启用？}
  A -->|否| N[不可用]
  A -->|是| B{本人拥有？}
  B -->|是| O[使用自有资产]
  B -->|否| C{共享到本空间？}
  C -->|否| N
  C -->|是| S[借用共享资产]
```

环境和智能体要分别判断。即使智能体绑定了某个环境，分享智能体也不会自动分享环境。

## 空间生命周期与默认工作台

- **默认工作台**：启用账号首次打开工作台（`GET /api/chat-spaces`）时，若名下尚无默认空间，系统按唯一约束幂等创建默认空间并将该用户设为 `OWNER`；默认空间**不可归档**（返回 `409 DEFAULT_SPACE`）。
- **普通空间**：启用账号可创建，创建者同时成为 `OWNER`。创建和改名都先去掉标题两端空白，结果须为 1–256 个 Unicode 码点，不含控制字符。
- **列表**：只列自己仍是成员的空间。先列未归档空间；已归档空间按归档时间升序排列，各组中再按标题、数字 ID 排序。默认空间标记不代替成员资格；退出后再次打开工作台不会自动重新加入。
- **重命名与归档**：仅空间 `OWNER` 可改名或归档、恢复普通空间。先核对 `expectedVersion`（规范非负十进制字符串），不符返回 `409 version_conflict`，应刷新后再操作。只有标题或归档状态实际改变才递增空间 `version`；目录编辑不使用该版本。
- **归档限制**：归档后（`archived_at` 非空），改名、变更成员或共享、编辑目录、向本空间 Fork、新建会话或分支、提交新回合和变更定时任务会被拒绝（`409 SPACE_ARCHIVED`）。成员仍可读历史、向活跃空间 Fork，按原权限停止在途运行。`OWNER` 仍可查看垃圾箱，但不能恢复或永久删除其中的会话；可先取消归档。
- **归档范围**：归档和取消归档仅更新空间本身。定时任务保留启用状态，到期时自行跳过归档期间的触发点。
- **与系统管理员角色隔离**：空间权限完全取决于成员角色表；Studio 系统 `ADMIN` 不享有任何空间访问或管理特权。

## 成员角色与停用账号规则

邀请直接建立成员关系，无需对方确认。Web API 中的 `spaceId`、`userId` 和资产 ID 都是规范正十进制身份，在 JSON 中用字符串表示。普通成员执行仅限所有者的成员管理操作会收到 `403 CHAT_SPACE_OWNER_REQUIRED`。下列写操作都要求空间未归档，包括本人退出。

| 操作 | 权限与边界约束 |
| --- | --- |
| **查看成员列表** | `GET /api/chat-spaces/{spaceId}/members` 对全部空间成员开放；已停用的成员仍显示其原始用户名 |
| **查看可邀请目录** | `GET /api/chat-spaces/{spaceId}/user-directory` 所有成员均可查，列出全部启用账号，不排除已有成员 |
| **邀请或变更角色** | `PUT /api/chat-spaces/{spaceId}/members/{userId}` 仅 `OWNER` 可调；目标必须为启用账号（否则返回 404，资源为 `user`），`role` 必填 `OWNER` 或 `MEMBER`；重复设置同一角色不改数据 |
| **移出成员 / 主动退出** | 移出他人要求 `OWNER`，可移出停用成员。本人可用自己的成员路径或 `DELETE .../membership` 退出。移除不存在的成员返回 404 |

降级、移出或退出前，Server 锁住空间并检查是否还剩其他 `OWNER`，否则返回 `409 LAST_OWNER`。这避免了两位所有者同时退出后无人管理。检查按角色记录计数，停用账号也算在内。

[成员服务](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceService.java)降级 `OWNER` 时还会删除该成员在此空间的垃圾箱删除确认。降级后仍能整理普通目录，但即使后来升回 `OWNER`，也要重新预览才能永久删除。

移除成员时先记下其共享的资产，再删除成员。共享记录随之级联删除，同一事务关闭此人创建的定时任务和其他成员依赖这些共享的定时任务。`ScopeAccessChanged` 事件在提交后触发运行资格复核。

## 资产共享与脱敏投影

- **仅共享环境与智能体**：成员只能把自己拥有且可用的 `Environment` 或 `Agent` 共享给所在空间（`PUT .../environments/{id}`、`PUT .../agents/{id}`）；`Provider`、`Model` 与 `Plugin` 始终归属个人，不支持共享。
- **共享不等于就绪**：共享时不要求环境在线。资产不存在或不属本人返回 `404 RESOURCE_NOT_FOUND`；锁定后发现资产已删除或所有者不可用，返回 `409 ASSET_UNAVAILABLE`。重复共享不会替换已有授权。
- **[取消共享](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceShares.java)**：只删除本人在该空间建立的共享。没有匹配记录时不做变更；实际撤回时，同事务关闭他人依赖该资产的定时任务，并发出 `ScopeAccessChanged` 事件，提交后复核并停止失权运行。
- **脱敏目录投影**：
  - `GET /api/chat-spaces/{spaceId}/environments`：返回当前成员在本空间可用的未删除环境（自有 + 共享），包含标识、名称、归属、共享标记、连接状态、状态过期时间和能力列表，不含凭据或宿主配置。`status` 为 `READY` 表示连接就绪；能否使用某项能力还要看协商结果。
  - `GET /api/chat-spaces/{spaceId}/agents`：只投影脱敏字段（身份、所有者、是否已共享、名称、描述、Driver、运行时，以及绑定环境的 ID、名称和在线状态），绝不泄露模型配置、系统提示词或密钥。

## HTTP 路由速览

统一前缀 `/api/chat-spaces`：

| 路径 | 方法 | 用途 |
| --- | --- | --- |
| `/` | `GET` / `POST` | 打开工作台（幂等确保默认空间）；新建普通空间 |
| `/{spaceId}` | `PATCH` | 重命名空间（`expectedVersion` CAS） |
| `/{spaceId}/archive` | `PUT` | 归档或恢复普通空间（`expectedVersion` CAS） |
| `/{spaceId}/members` | `GET` | 查询空间成员列表 |
| `/{spaceId}/members/{userId}` | `PUT` / `DELETE` | 邀请、修改启用成员角色或移出成员 |
| `/{spaceId}/membership` | `DELETE` | 成员主动退出空间 |
| `/{spaceId}/user-directory` | `GET` | 列出当前可邀请的启用账号 |
| `/{spaceId}/environments`、`/{spaceId}/agents` | `GET` | 查询本空间内当前成员可用的脱敏环境与 Agent |
| `/{spaceId}/environments/{id}`、`/{spaceId}/agents/{id}` | `PUT` / `DELETE` | 共享本人资产到空间或取消本人共享 |

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
