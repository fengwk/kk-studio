# Client 实时事件网关规格

本篇定义 `/ws/client` 入口的握手与关闭码、可订阅资源与刷新动作、背压策略参数、跨节点订阅租约及权限回收契约。

## 握手与终止码

- **接入路径与准入**：`/ws/client?build=<Studio 版本>`，先验证精确 `Origin`（失败 HTTP 403 `INVALID_ORIGIN`），再验证 LoginSession Cookie（失败 HTTP 401 `NOT_AUTHENTICATED`）。以下关闭码用于已升级的连接。
- **确定性关闭码**：
  - 构建版本不符：以 **`4000 STUDIO_VERSION_CHANGED`** 关闭；
  - 鉴权失效：以 **`4001 NOT_AUTHENTICATED`** 关闭整条 WebSocket 连接，并立即释放全部订阅与 IDE 使用证明。
- **允许的多路复用流**：仅接受 `events` 与 `relay` 两类流；`events` 首帧返回 `connected(eventNodeId, connectionId, heartbeatIntervalMillis)`。

## 订阅集、增量合并与刷新动作

- **8 类可订阅资源**：
  - **带 ID（4 类）**：`thread`、`thread-tree`、`chat-space`、`chat-space-tree`（`thread` 可带 `afterEntryId`；两种树按用户隔离有界增量缓存，`chat-space-tree` 用 `afterTreeVersion`，`thread-tree` 用 `afterTreeCursor`）；
  - **无 ID（4 类）**：`actor-threads`、`interactions`、`environments`、`chat-spaces`。
- **空间目录**：`snapshot` 的 `data` 为 `{treeVersion, groups, sessions}`，`sessions` 中每项为 `{id, groupId, position, title, branches, environmentId, cwd, createdByUserId}`，`id` 是会话 UUID，根目录的 `groupId` 为 `null`，`branches` 为数组，允许为空。`delta` 的 `data` 为 `{fromCursor, groups, sessions, removedGroupIds, removedSessionIds}`。仅在 `fromCursor` 与本地游标一致时按 ID 更新和删除，再采用外层 `cursor`。目录游标是 `treeVersion` 的规范非负十进制字符串。
- **执行树**：游标为当前用户可见节点列表规范 JSON 的 SHA-256 小写十六进制串，增量以 `fromCursor` 标明起点，携带 `nodes` 和 `removedThreadIds`。
- **`refresh` 动作**：支持对已订阅的 `thread`、`thread-tree` 主动索取最新完整快照；其它资源回 `INVALID_REFRESH_RESOURCE`，未订阅资源回 `RESOURCE_NOT_SUBSCRIBED`。
- **资源级错误**：`RESOURCE_NOT_FOUND`（未知资源或失权）、`INVALID_REFRESH_RESOURCE`、`RESOURCE_NOT_SUBSCRIBED`、`THREAD_SNAPSHOT_FAILED` 与 `TREE_SNAPSHOT_FAILED` 只影响对应资源，保留事件流。

## 背压、租约与授权契约

| 项目 | 精确契约 |
| --- | --- |
| **每连接软策略快照** | 连接建立时冻结 `applicationEventQueueCapacity`、`applicationEventMaxBytes`、`applicationEventSendTimeoutMillis`、`applicationEventHeartbeatIntervalMillis`；队列满载、字节超限或发送超时均以 **`BACKPRESSURE`** 重置 `events` 流 |
| **大快照降级** | `thread` 快照或 `thread-tree`、`chat-space-tree` 的快照或增量超过单帧预算时发 `snapshot-ref`，客户端通过 HTTP 回读。`thread` 的 `snapshot-ref` 帧必带顶层 `version`（取快照 `thread.version` 的规范十进制字符串），同一订阅同版本去重，正常快照或取消订阅清除去重记录；两种树均不带 `version` |
| **权限复核失权** | `chat_space_access` 通知与监听重连触发订阅复核，发送带 ID 资源帧前再校验登录与可见性，失权移除订阅并返回 **`RESOURCE_NOT_FOUND`** |
| **跨节点实时租约** | 首个本地 `thread` 订阅在 `realtime_subscription` 登记 **45 秒**租约，每 **15 秒**续租 |
| **IDE 使用证明** | `events` 流传输 `ide-use` / `ide-use-accepted`；连接注销时向曾获准环境发布瞬时 `ide_connection_ended` 触发旧代次数据流释放 |
| **文件授权与 P2P 信令** | `events` 流传输 `file-grant`（`upload` / `read`）→ `file-grant-result` 与 WebRTC `p2p-offer` / `p2p-answer` 信令帧；空间权限变更或环境删除通知触发异步复核，活动文件授权另按 **30 秒**固定延迟复核。失权或账号停用触发撤销，Daemon 按撤销消息或本地租约到期关闭活动流 |

## 参考文档

- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Client 实时事件网关](client-events.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
