# ChatSpace 模块

ChatSpace 的成员可共同维护目录。OWNER 管理空间和成员，至少保留一名 OWNER；Studio 的 ADMIN 身份不改变空间权限。`ChatSpaceService.openWorkbench` 首次调用时创建个人默认空间及 OWNER 成员关系，归档和恢复只改变普通空间的列表状态，不修改共享、放置和排期。

## 准入与目录

平台 `ChatSpaceAccess` 组合 `ChatSpaceRelations` 的成员、共享、放置事实与个人资产查询。`canUseEnv` 和 `canUseAgent` 检查账号、成员（有空间时）、资产可用状态，以及自有或直接共享；个人入口只接受自有。查询结果不代替接受事务中的授权。`lockUse` 在调用方的 Read Committed 事务中一次锁定 Actor、发现的全部资产所有者、空间与成员、资产、实际依赖的共享边，返回资格来源及资产所有者。调用方随后才锁放置、排期或 Harness；宿主 I/O 必须在持锁事务外。`visiblePlacement` 只验证内容可读，不代表可以使用放置中的 Environment；`lockVisiblePlacement` 在事务结束前保护成员资格和放置。

分组与内容各有独立的同级序列。目录写入在空间排他锁内检查 `tree_version`，移动分组不能形成环；放置移动只改变分组和位置。Session 所属空间、Environment、cwd 和 Canvas 身份不随整理改变。Canvas 新建在同一事务中保存文档、放置和创建回执；重放相同请求返回初次创建的树版本。深删同时检查目录版本和 Canvas revision；文档拒绝删除时，放置及排序不变。

## HTTP 与工作台

`GET /api/chat-spaces` 列出当前账号的空间并确保默认空间存在。`POST /api/chat-spaces` 新建空间，`PATCH /{spaceId}` 改名，`PUT /{spaceId}/archive` 切换归档状态（以上相对 `/api/chat-spaces`）。改名和归档校验 `expectedVersion`。`GET /{spaceId}/members` 列出成员及角色，`PUT` / `DELETE /{spaceId}/members/{userId}` 管理成员，`DELETE /{spaceId}/membership` 退出；`GET /{spaceId}/user-directory` 只返回启用账号的 `id` 与 `username`。

`GET /{spaceId}/environments` 列出自有及已共享的可用环境，返回 `id`、名称、所有者、在线状态和 `sharedInSpace`。`GET /{spaceId}/agents` 只列出本空间共享且可用的 Agent，返回 `id`、`name`、`description`、`driver`、`runtime`，不返回所有者或私有配置。对 `/environments/{id}` 或 `/agents/{id}` 执行 `PUT` / `DELETE` 以共享或撤回本人资产。独立 IDE 使用自有环境；在 IDE open 请求中显式指定 `chatSpaceId` 可使用该空间的共享环境，视图数据授权按绑定的空间复核。

`GET /{spaceId}/tree` 返回 `treeVersion` 以及扁平 `groups`、`items`，由 `parentId` / `groupId` 与 `position` 还原分组和内容序列。通过 `/groups` 及 `/groups/{groupId}` 创建、改名、删除分组，通过 `/groups/{groupId}/position` 或 `/items/{id}/position` 移动和排序（`PUT`、零基同级索引）。`/canvases` 创建需要 `Idempotency-Key`；`PATCH` / `DELETE /canvases/{id}` 同时校验 `expectedTreeVersion` 与 `expectedRevision`。版本使用十进制字符串，过期版本返回 HTTP 409。

## 执行目录

执行中的 `kk-cli space inspect` 查看本次执行的空间、`environmentId`、`cwd` 及顶层目录。传入 `--cursor <childrenCursor>` 展开分组或会话；展开会话只显示公开执行分支。每页最多 100 行，`parentId` 表示当前展开的对象；传入 `--cursor <nextCursor>` 继续同级目录，`nextCursor` 为 `null` 表示已读完。展开和翻页都须有当前空间的有效执行与访问资格。

## 失效通知

- `chat_space_changed`：载荷是空间 UUID。Web 事件流在 `chat-space`（指定空间 ID）和 `chat-spaces`（当前账号的列表，不携带空间 ID）资源上发送 `changed`，数据为空对象；消费端重新读取授权视图。
- `chat_space_access`：成员退出或移除为 `<space UUID>:member:<user UUID>`；取消共享为 `<space UUID>:environment:<environment UUID>` 或 `<space UUID>:agent:<agent UUID>`；资产归档为 `archive:<environment|agent>:<asset UUID>`，账号停用为 `disabled:<user UUID>`。订阅方需要复核所依赖的资格，而不是只按通知中的用户过滤。

成员退出、移除、取消共享、资产归档或账号停用时，在同一事务中暂停依赖失效资格的启用排期并删除 SCHEDULE Work，保留运行历史。`ProductAccessRevocation` 在执行平台写入前取得账号和受影响空间锁；归档删除共享边，停用保留共享边但不再授权。通知由 `NotificationBus` 在提交后投递，仅用于加快失效；重连或检测到缺口时重新读取当前状态。

上级：[系统设计](../system-design.md)。
