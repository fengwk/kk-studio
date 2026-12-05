# ChatSpace 模块

ChatSpace 的成员可共同维护目录。OWNER 管理空间和成员，至少保留一名 OWNER；Studio 的 ADMIN 身份不改变空间权限。`ChatSpaceService.openWorkbench` 首次调用时创建个人默认空间及 OWNER 成员关系，归档和恢复只改变普通空间的列表状态，不修改共享、放置和排期。

## 准入与目录

平台 `ChatSpaceAccess` 组合 `ChatSpaceRelations` 的成员、共享、放置事实与个人资产查询。`canUseEnv` 和 `canUseAgent` 检查账号、成员（有空间时）、资产可用状态，以及自有或直接共享；个人入口只接受自有。查询结果不代替接受事务中的授权。`lockUse` 在调用方的 Read Committed 事务中一次锁定 Actor、发现的全部资产所有者、空间与成员、资产、实际依赖的共享边，返回资格来源及资产所有者。调用方随后才锁放置、排期或 Harness；宿主 I/O 必须在持锁事务外。`visiblePlacement` 只验证内容可读，不代表可以使用放置中的 Environment；`lockVisiblePlacement` 在事务结束前保护成员资格和放置。

分组与内容各有独立的同级序列。目录写入在空间排他锁内检查 `tree_version`，移动分组不能形成环；放置移动只改变分组和位置。Session 所属空间、Environment、cwd 和 Canvas 身份不随整理改变。Canvas 新建在同一事务中保存文档、放置和创建回执；重放相同请求返回初次创建的树版本。深删同时检查目录版本和 Canvas revision；文档拒绝删除时，放置及排序不变。

## 失效通知

- `chat_space_changed`：载荷是空间 UUID；收到后按当前授权刷新空间、目录或定时任务视图。
- `chat_space_access`：载荷是 `<space UUID>:member:<user UUID>`、`<space UUID>:environment:<environment UUID>` 或 `<space UUID>:agent:<agent UUID>`。成员失效还涉及该成员的共享；订阅方需要复核所依赖的资格，而不是只按通知中的用户过滤。

成员退出、移除或取消共享时，在同一事务中暂停依赖失效资格的启用排期并删除 SCHEDULE Work，保留运行历史。通知由 `NotificationBus` 在提交后投递，仅用于加快失效；重连或检测到缺口时重新读取当前状态。

上级：[系统设计](../system-design.md)。
