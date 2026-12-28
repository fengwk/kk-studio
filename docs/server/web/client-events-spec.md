# Client 实时事件网关规格

接入 `/ws/client` 时要区分三种失败范围：登录失效会关闭整条连接，事件协议错误会结束 `events` 流，单个资源失权则只移除相应订阅。

## 握手与终止码

- **接入路径与准入**：`/ws/client?build=<Studio 版本>`，先验证精确 `Origin`（失败 HTTP 403 `INVALID_ORIGIN`），再验证 LoginSession Cookie（失败 HTTP 401 `NOT_AUTHENTICATED`）。以下关闭码用于已升级的连接。
- **确定性关闭码**：
  - `build` 缺失、重复或与发行版本不符：以 **`4000 STUDIO_VERSION_CHANGED`** 关闭；
  - 鉴权失效：以 **`4001 NOT_AUTHENTICATED`** 关闭整条 WebSocket 连接，并立即释放全部订阅与 IDE 使用证明。
- **允许的多路复用流**：仅接受 `events` 与 `relay`，其他流以 `UNSUPPORTED_STREAM_TYPE` 重置。`events` 带开流参数时以 `PROTOCOL_ERROR` 重置。成功后首帧为 `connected(eventNodeId, connectionId, heartbeatIntervalMillis)`。
- **消息编码**：`events` 每帧先写 4 字节无符号大端正文长度，再写 UTF-8 JSON。客户端发来的正文长度须在 1 字节到 **2,097,148 字节**（`2 MiB - 4`，即含 4 字节前缀不超过 2 MiB）之间（固定入站上限，不随出站预算缩小）。长度非法、正文截断、编码错误、未知帧类型或资源种类、字段不符时尝试发送 `INVALID_FRAME` 并结束事件流，不要求关闭底层连接。
- **浏览器端限额**：接收单帧正文最大 **16 MiB**。待发消息连同长度前缀总字节最多 **2 MiB**（单条正文在无排队时最多 2,097,148 字节）、**512** 条，正在写入的一条也计入字节与条数；超出待发上限或单帧编码超限会关闭浏览器事件通道（关闭 WebSocket 连接）并使本次发送返回失败。`ide-use` 等待确认最长 **15 秒**，超时后由调用方按未确认处理。

## 订阅集、增量合并与刷新动作

`subscribe`、`unsubscribe`、`refresh` 均须带 `resource`。只有订阅时可以附加对应的追帧字段。`subscribed` 的 `cursor` 对分支和仅提示变更的资源固定为 `"0"`，不是分支业务版本；分支快照和实时事件不带游标。

- **可订阅资源**：
  - **带 ID（4 类）**：`thread`、`thread-tree`、`chat-space`、`chat-space-tree`（`thread` 可带 `afterEntryId`；两种树按用户隔离有界增量缓存，`chat-space-tree` 用 `afterTreeVersion`，`thread-tree` 用 `afterTreeCursor`）；
  - **无 ID（4 类）**：`actor-threads`、`interactions`、`environments`、`chat-spaces`。
- **空间目录**：`snapshot` 的 `data` 为 `{treeVersion, groups, sessions}`，`sessions` 中每项为 `{id, groupId, position, title, threads, environmentId, cwd, createdByUserId}`，`id` 是会话 UUID，根目录的 `groupId` 为 `null`，`threads` 为数组，允许为空。`delta` 的 `data` 为 `{fromCursor, groups, sessions, removedGroupIds, removedSessionIds}`。仅在 `fromCursor` 与本地游标一致时按 ID 更新和删除，再采用外层 `cursor`。目录游标是 `treeVersion` 的规范非负十进制字符串。
- **执行树**：游标为当前用户可见节点列表规范 JSON 的 SHA-256 小写十六进制串，增量以 `fromCursor` 标明起点，携带 `nodes` 和 `removedThreadIds`。
- **`refresh` 动作**：支持对已订阅的 `thread`、`thread-tree` 主动索取最新完整快照；其它资源回 `INVALID_REFRESH_RESOURCE`，未订阅资源回 `RESOURCE_NOT_SUBSCRIBED`。执行树显式刷新入队被拒时回资源错误 `TREE_SNAPSHOT_FAILED`，普通变更入队被拒则发 `resync`。
- **资源级错误**：`RESOURCE_NOT_FOUND`（指定资源不存在或失权）、`INVALID_REFRESH_RESOURCE`、`RESOURCE_NOT_SUBSCRIBED`、`THREAD_SNAPSHOT_FAILED` 与 `TREE_SNAPSHOT_FAILED` 只影响对应资源，保留事件流。
- **交互的环境失效提示**：环境变更在出站查权线程池（`applicationEventAdmissionExecutor`）异步解析正在等待该环境的去重执行根。去重后的根数 `>= max(1, applicationEventQueueCapacity)`、根查询失败或解析任务被调度器拒绝时，只发一个 `interactions` 的 `resync`，不按根逐个发送 `changed`；未达上限时只对解析出的每个根发一次 `changed`。

## 背压、租约与授权契约

| 项目 | 精确契约 |
| --- | --- |
| **事件流限额** | WebSocket 建连时固定设置，各事件流独立排队。`applicationEventQueueCapacity` 默认 512 条，也限制单订阅与建立期缓冲；`applicationEventMaxBytes` 默认 2 MiB。单帧正文预算为 `min(applicationEventMaxBytes, 16 MiB)`，待发正文总字节预算为 `applicationEventMaxBytes` 本身（不套 16 MiB 上限）。非快照事件帧超单帧预算时改发该资源 `resync`；发送队列满、待发字节超限、写入超过 `applicationEventSendTimeoutMillis`（默认 10,000 ms）或 `snapshot-ref` 自身编码超单帧预算时，以 `BACKPRESSURE` 结束事件流。`applicationEventHeartbeatIntervalMillis` 默认 20,000 ms |
| **大快照降级** | `thread` 快照或 `thread-tree`、`chat-space-tree` 的快照或增量超过单帧预算时发 `snapshot-ref`，客户端通过 HTTP 回读。`thread` 的 `snapshot-ref` 帧必带顶层 `version`（取快照 `thread.version` 的规范十进制字符串），和 `fingerprint`（快照投影 JSON 的 SHA-256，64 位小写十六进制）。同一订阅按指纹去重；正常快照、显式刷新或取消订阅清除去重记录。两种树均不带这两个字段 |
| **权限复核失权** | 每隔 59 秒检查登录和订阅权限，`chat_space_access` 通知与监听重连另触发复核，不推迟周期检查，发送带 ID 资源帧前再校验登录与可见性，失权移除订阅并返回 **`RESOURCE_NOT_FOUND`** |
| **跨节点实时租约** | 启用跨节点路由时，首个本地 `thread` 订阅在 `realtime_subscription` 登记租约，默认有效 45 秒、每 15 秒续租，由 `kk-studio.cluster` 配置 |
| **IDE 使用证明** | `events` 流传输 `ide-use` / `ide-use-accepted`；连接注销时向曾获准环境发布瞬时 `ide_connection_ended` 触发旧代次数据流释放 |
| **文件授权与 P2P 信令** | `events` 流传输 `file-grant`（`upload` / `read`）→ `file-grant-result` 与 WebRTC `p2p-offer` / `p2p-answer` 信令帧；空间权限变更或环境删除通知触发异步复核，活动文件授权另按 **30 秒**固定延迟复核。失权或账号停用触发撤销，Daemon 按撤销消息或本地租约到期关闭活动流 |

## 授权与信令帧

以下请求用 `type` 区分，ID 与 `createKey` 用规范 UUID。字段集由[事件编解码器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/EventFrameCodec.java)校验。

- `file-grant` 必填 `mode`、`requestId`、`chatSpaceId`、`operationId`、`publicKey`。`read` 另带 `receiptId`；`upload` 另带 `environmentId`、`cwd`，已有分支须同时提供 `sessionId` 和 `threadId`，创建会话或分支则只提供 `createKey`。两种目标不能混用。即使多个分支共用同一路径，上传回执也只能由绑定的目标消费。
- `file-grant-result` 回传 `requestId`。成功返回 `grant`，包含 `environmentId`、`daemonInstanceId`、`daemonPublicKey` 和 `p2p`（`null` 或含 `stunUrls`）。失败返回 `status`：环境离线 `OFFLINE`，回执过期 `EXPIRED`、不可用 `UNAVAILABLE`，元数据非法 `INVALID_METADATA`，其他拒绝 `DENIED`，内部失败 `FAILED`。
- `p2p-offer` 必填 `signalId`、`environmentId`、`daemonInstanceId`、`publicKey` 和 `offer`（UTF-8 最多 16 KiB）。`p2p-answer` 按 `signalId` 关联。此处和 `ide-use` 的公钥均为 32 字节、无填充 Base64URL。
- `ide-use` 提交 `browserSessionId`、`revision`（正十进制字符串）、`publicKey` 和完整 `views`（最多 64 项，`viewId` 不重复）。每项含 `environmentId`、`viewId`、`claimId`，待绑定项提供开窗意图，已绑定项提供正十进制字符串 `bindingEpoch`。
- 同一连接不能更换 `browserSessionId`。名单变化须递增 `revision`，同版本只接受相同内容；冲突返回 `IDE_USE_REJECTED`。接受或原样重发均返回 `ide-use-accepted`，带 `revision` 和待绑定项的 `intents[{viewId, claimId, intentRevision}]`。

## 参考文档

- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Client 实时事件网关](client-events.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
