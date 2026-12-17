# 空间、成员与资产共享

每个协作空间（`ChatSpace`）都是独立的工作边界：本篇说明空间生命周期与归档只读态、成员角色与停用账号处理，以及把个人 `Environment` / `Agent` 共享给空间时的权限与脱敏投影规则（源码位于 [`server/apps/chat-space`](../../../server/apps/chat-space/pom.xml)）。

## 空间生命周期与默认工作台

- **默认工作台**：启用账号首次打开工作台（`GET /api/chat-spaces`）时，若名下尚无默认空间，系统按唯一约束幂等创建默认空间并将该用户设为 `OWNER`；默认空间**不可归档**（返回 `409 DEFAULT_SPACE`）。
- **重命名与归档**：仅空间 `OWNER` 可改名（`PATCH /api/chat-spaces/{spaceId}`）或归档/恢复普通空间（`PUT /api/chat-spaces/{spaceId}/archive`），均校验 `expectedVersion` 乐观锁（CAS）；列表按未归档优先、标题升序排列。
- **归档即只读**：空间归档（`archived_at` 非空）后，所有针对该空间的写操作（改名、成员与共享变动、目录编辑、新建会话/画布/Branch、向本空间 Fork、提交新回合、编辑或运行画布、变更排期）均返回 **`409 SPACE_ARCHIVED`**。仍允许的操作只有：只读浏览历史、从本空间 Fork 到其他活跃空间、停止已在途的运行，以及由 `OWNER` 取消归档。
- **归档无损停放排期**：归档同事务仅卸下空间内排期的 `durable_work` 闹钟、不改写 `enabled`；取消归档时自动复核创建者与资产资格，为仍有效的排期重装下一个未来触发时刻。
- **与系统管理员角色隔离**：空间权限完全取决于成员角色表；Studio 系统 `ADMIN` 不享有任何空间访问或管理特权。

## 成员角色与停用账号规则

| 操作 | 权限与边界约束 |
| --- | --- |
| **查看成员列表** | `GET /api/chat-spaces/{spaceId}/members` 对全部空间成员开放；已停用的既有老成员仍显示其原始用户名 |
| **查看可邀请目录** | `GET /api/chat-spaces/{spaceId}/user-directory` 仅列出当前启用中的账号，不包含已停用账号 |
| **邀请或变更角色** | `PUT /api/chat-spaces/{spaceId}/members/{userId}` 仅 `OWNER` 可调；目标必须为启用账号（已停用账号返回 `404 user`）；降级最后一名 `OWNER` 返回 **`409 LAST_OWNER`** |
| **移出成员 / 主动退群** | `DELETE .../members/{userId}`（`OWNER`）与 `DELETE .../membership`（本人）均禁止移除最后一名 `OWNER`；移出同时级联清理该成员共享给本空间的资产边、永久暂停受影响排期，并发布 `ScopeAccessChanged` 领域事件异步停止失权运行 |

## 资产共享与脱敏投影

- **仅共享环境与智能体**：成员只能把自己拥有且可用的 `Environment` 或 `Agent` 共享给所在空间（`PUT .../environments/{id}`、`PUT .../agents/{id}`）；`Provider`、`Model` 与 `Plugin` 始终归属个人，不支持共享。
- **取消共享**：由资产所有者本人取消共享（`DELETE .../environments/{id}`、`DELETE .../agents/{id}`），同事务删除共享边、永久暂停他人依赖该资产的排期，并发出 `ScopeAccessChanged` 领域事件异步停止在途运行（移出成员时同样级联取消该成员的全部共享边）。
- **脱敏目录投影**：
  - `GET /api/chat-spaces/{spaceId}/environments`：返回当前成员在本空间可用的未删除环境（自有 + 共享），仅含标识、名称、归属、共享标记与基于 `READY` 租约的在线状态，不含任何凭据或宿主配置。
  - `GET /api/chat-spaces/{spaceId}/agents`：仅投影 7 项脱敏字段（`id`、`ownerId`、`sharedInSpace`、`name`、`description`、`driver`、`runtime`），绝不泄露模型配置、系统提示词或密钥。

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
