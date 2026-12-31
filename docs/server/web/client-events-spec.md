# Client 实时事件网关规格

接入 `/ws/client` 时要区分三种失败范围：登录失效会关闭整条连接，事件协议错误会结束 `events` 流，单个资源失权则只移除相应订阅。

## 握手与终止码

- **接入路径与准入**：`/ws/client?build=<Studio 版本>`，先验证精确 `Origin`（失败 HTTP 403 `INVALID_ORIGIN`），再验证 LoginSession Cookie（失败 HTTP 401 `NOT_AUTHENTICATED`）。以下关闭码用于已升级的连接。
- **确定性关闭码**：
  - `build` 缺失、重复或与发行版本不符：以 **`4000 STUDIO_VERSION_CHANGED`** 关闭；
  - 鉴权失效：以 **`4001 NOT_AUTHENTICATED`** 关闭整条 WebSocket 连接；发关闭码前先撤销该连接所有事件流的订阅与 IDE 使用证明。
- **允许的多路复用流**：仅接受 `events` 与 `relay`，其他流以 `UNSUPPORTED_STREAM_TYPE` 重置。`events` 带开流参数时以 `PROTOCOL_ERROR` 重置。成功后首帧为 `connected(eventNodeId, connectionId, heartbeatIntervalMillis)`。
- **消息编码**：`events` 每帧先写 4 字节无符号大端正文长度，再写 UTF-8 JSON。客户端发来的正文长度须在 1 字节到 **2,097,148 字节**（`2 MiB - 4`，即含 4 字节前缀不超过 2 MiB）之间（固定入站上限，不随出站预算缩小）。长度非法、正文截断、编码错误、未知帧类型或资源种类、字段不符时尝试发送 `INVALID_FRAME` 并结束事件流，不要求关闭底层连接。
- **浏览器端限额**：接收单帧正文最大 **16 MiB**。待发消息连同长度前缀总字节最多 **2 MiB**（单条正文在无排队时最多 2,097,148 字节）、**512** 条，正在写入的一条也计入字节与条数；超出待发上限或单帧编码超限会关闭浏览器事件通道（关闭 WebSocket 连接）并使本次发送返回失败。

### 断线后是否重连？

[浏览器连接状态机](../../../client/web/src/platform/app-events/connection.ts)从发起连接开始计时。通道打开即可重订，只有收到 `connected` 才进入 `ready`，重置退避计数。`heartbeatIntervalMillis` 是正十进制字符串，进入 `ready` 后每条有效消息都重新开始存活计时。

| 观察到的信号 | 浏览器动作 |
| --- | --- |
| 15 秒内未完成握手，或连续 3 个心跳间隔未收到消息 | 作废旧通道，退避重连 |
| 普通传输中断，包括单独重置 `events` 引起的断线 | 按 250、500、1,000、2,000、5,000、10,000 ms 退避，最后一级重复；每次另加小于基数 20% 的非负随机延迟 |
| `1012` | 零延迟安排重连 |
| `4001` | 断开并通知登录过期 |
| `4000` 且原因为 `STUDIO_VERSION_CHANGED` | 停止重连，报告版本变化 |
| `1002`、`1008`、客户端协议解析错误或不带资源的 `INVALID_FRAME` | 按协议或策略错误停止重连 |

[连接管理器](../../../client/web/src/platform/app-events/manager.ts)在通道关闭和重新打开时都推进本地代次，清空身份和 IDE 使用列表版本。`file-grant`、`p2p-offer`、`ide-use` 各等候最多 15 秒；换代时未完成请求全部失败，不随订阅自动重放。新 `connected` 提供新的 `connectionId`，`eventNodeId` 标识接入节点。

## 订阅集、增量合并与刷新动作

`subscribe`、`unsubscribe`、`refresh` 均须带 `resource`；附加字段只允许出现在对应资源的 `subscribe` 帧。`type` 和 `kind` 按固定英文小写字面量匹配，与界面语言和 JVM 默认地区设置（locale）无关。即使默认地区为土耳其 `tr-TR`，仍写 `interactions`、`environments`，不传 `locale`。重复 JSON 字段或正文后另有 JSON 值也按非法帧处理。

业务 ID（包括 `resource.id`、`afterEntryId`）均为规范正十进制字符串。连接、节点和订阅代次分别使用 UUID，不是业务 ID。

| 资源 `kind` | `resource.id` | `subscribe` 附加字段 | 交付 |
| --- | --- | --- | --- |
| `thread` | Thread ID | 可选 `afterEntryId` | `snapshot`、`realtime`，事件不带游标 |
| `thread-tree` | Thread ID | 可选 `afterTreeCursor` | `snapshot`、`delta`，事件带外层 `cursor` |
| `space-tree` | 空间 ID | 必填 `subscriptionId`（规范 UUID） | `snapshot`、`delta`，详见下文 |
| `space` | 空间 ID | 无 | `changed`，回读 HTTP |
| `actor-threads`、`interactions`、`environments`、`spaces`、`workbench-tabs`、`assets`、`schedules` | 无 | 无 | `changed`，回读 HTTP |

除两种树外，`subscribed.cursor` 固定为 `"0"`，不是业务版本。提示型 `changed` 的 `data` 为 `{}`，但 `interactions` 携带 `{rootThreadId}` 并单独裁决该执行根的可见性；单个根失权不撤销全局待办订阅。`workbench-tabs`、`assets`、`schedules` 由 Server 按登录用户绑定，订阅不得提供账号或资源 ID。分别回读工作台标签、相关资产和个人定时任务。

### 对话分支（`thread`）

`afterEntryId` 表示已有路径的末条记录，不是 `thread.version`。显式 `refresh` 清空接续位置，要求完整快照。`resync` 与 `snapshot-ref` 都可触发浏览器补读，后者另带版本和指纹。

```mermaid
---
title: 分支补读
---
sequenceDiagram
  participant C as 浏览器
  participant S as Server
  S->>C: 提示补读
  C->>S: 取消分支订阅
  C->>S: HTTP 请求完整快照
  S-->>C: 返回快照或错误
  C->>C: 校验代次、路径和版本
  C->>S: 从缓存末端重订
```

同一分支恢复期间不并发补读。旧代次响应不得写回；完整快照须匹配分支、`baseEntryId` 为 `null` 且路径连续至末端。超大快照补读的合并版本不得低于提示版本。非显式恢复跳过更旧或同版本同指纹的重复尝试，同版本不同指纹仍可触发补读。

### 空间目录（`space-tree`）

- 每次订阅（包括首连、重连和资源 `resync` 后）使用新的 `subscriptionId`。`subscribed`、`event`、`snapshot-ref`、`resync` 及该订阅的资源错误原样回传 ID。客户端丢弃不匹配当前代次的帧。目录无版本或游标，不提交追帧字段。
- Server 先注册监听和缓冲提示，再读取当前成员可见的完整快照，快照入队后处理缓冲提示。断开、取消、替换订阅时释放对应监听句柄，旧投影不能向新订阅交付。
- `snapshot.data` 为 `{folders, sessions}`；`folders` 元素为 `{id, parentId, name, position}`；`sessions` 元素为 `{id, folderId, position, title, threads, environmentId, workspaceMode, cwd, createdByUserId}`。`threads` 可为空数组，元素为 `{id, title, cwd, headEntryId, canCompare}`。根层的 `parentId` / `folderId` 为空，`workspaceMode` 为 `EXISTING` 或 `MANAGED`，前者提供会话共享 `cwd`，后者的会话 `cwd` 为空，实际目录看各 Thread。
- `canCompare` 是[目录投影](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceTreeProjection.java)计算时的提示。会话须为 `MANAGED`、有多个公开分支且用户可使用环境；该分支当前 Agent 还须对用户可用、为启用 `shell` 的 Builtin 且用户有有效的 `READ` 权限。不能把另一成员的快照用作自己的授权依据。
- `delta.data` 为 `{folders, sessions, removedFolderIds, removedSessionIds}`。只在同一订阅内基于已入队投影按 ID 更新或删除；通知合并后读取当前目录，无差异不发帧。监听中断、在线投影失败或重算入队被拒会解除该订阅并发送 `resync`；首份投影失败返回 `TREE_SNAPSHOT_FAILED`，失权则返回 `RESOURCE_NOT_FOUND`。快照或增量过大改发 `snapshot-ref` 并清除增量基线；该订阅余下期间目录变化只发 HTTP 回读提示，权威入口是 `GET /api/spaces/{spaceId}/tree`。

[目录消费者](../../../client/web/src/features/space/useSpaceRealtime.ts)只在本代 `subscribed` 后处理数据。增量缺基线时重订；HTTP 模式忽略增量，回读途中再收到提示则标记一次后续读取。失权报告访问丢失，其他订阅错误清空目录并标记失败，手动重试从重订开始。

### 执行树（`thread-tree`）与主动刷新

游标为当前用户可见节点列表规范 JSON 的 SHA-256 小写十六进制串。`subscribed` 返回当前游标；`snapshot.data` 为 `{nodes}`，`delta.data` 为 `{fromCursor, nodes, removedThreadIds}`。客户端在 `fromCursor` 匹配本地基线时才合并增量并采用外层 `cursor`。重连可提交 `afterTreeCursor`：节点缓存最多保留 256 个「用户、执行根」组合，每组最多 16 个游标。找到基线时可接续，已是当前游标时无需补发，未知或已淘汰时返回 `resync`，客户端请求完整快照。

[执行树消费者](../../../client/web/src/features/thread/runtime/queries/useActiveThreadTree.ts)只为 `snapshot-ref` 走 HTTP。返回的树须有根、包含窗格绑定的分支，且已有根时不能换根。回读期间的重复提示合并，新的订阅确认或有效推送快照会取消在途回读。

- **`refresh` 动作**：支持对已订阅的 `thread`、`thread-tree` 主动索取最新完整快照；其它资源回 `INVALID_REFRESH_RESOURCE`，未订阅资源回 `RESOURCE_NOT_SUBSCRIBED`。执行树显式刷新入队被拒时回资源错误 `TREE_SNAPSHOT_FAILED`，普通变更入队被拒则发 `resync`。
- **资源级错误**：`RESOURCE_NOT_FOUND`（指定资源不存在或失权）、`INVALID_REFRESH_RESOURCE`、`RESOURCE_NOT_SUBSCRIBED`、`THREAD_SNAPSHOT_FAILED` 与 `TREE_SNAPSHOT_FAILED` 只影响对应资源，保留事件流。
- **交互的环境失效提示**：环境变更在出站查权线程池（`applicationEventAdmissionExecutor`）异步解析正在等待该环境的去重执行根。去重后的根数 `>= max(1, applicationEventQueueCapacity)`、根查询失败或解析任务被调度器拒绝时，只发一个 `interactions` 的 `resync`，不按根逐个发送 `changed`；未达上限时只对解析出的每个根发一次 `changed`。

## 背压、租约与授权契约

| 项目 | 精确契约 |
| --- | --- |
| **队列与心跳** | WebSocket 建连时固定设置，各事件流独立排队。`applicationEventQueueCapacity` 默认 512 条，也限制单订阅与建立期缓冲。`applicationEventHeartbeatIntervalMillis` 默认 20,000 ms |
| **正文预算** | `applicationEventMaxBytes` 默认 2 MiB。单帧正文预算为 `min(applicationEventMaxBytes, 16 MiB)`，待发正文总字节预算为 `applicationEventMaxBytes` 本身（不套 16 MiB 上限） |
| **超限处理** | 除下列大快照和树增量外，事件帧超单帧预算改发该资源 `resync`。发送队列满、待发字节超限或 `snapshot-ref` 自身超预算时以 `CANCEL` 重置事件流；写入超过 `applicationEventSendTimeoutMillis`（默认 10,000 ms）则用 `TIMEOUT` 重置。两者原因均为 `BACKPRESSURE`，不是 WebSocket 关闭码 |
| **大快照降级** | `thread` 快照或 `thread-tree`、`space-tree` 的快照或增量超过单帧预算时发 `snapshot-ref`，客户端通过 HTTP 回读。`thread` 的 `snapshot-ref` 帧必带顶层 `version`（取快照 `thread.version` 的规范十进制字符串），和 `fingerprint`（快照投影 JSON 的 SHA-256，64 位小写十六进制）。同一订阅按指纹去重；正常快照、显式刷新或取消订阅清除去重记录。两种树均不带这两个字段 |
| **跨节点实时租约** | 启用跨节点路由时，首个本地 `thread` 订阅在 `realtime_subscription` 登记租约，默认有效 45 秒、每 15 秒续租，由 `kk-studio.cluster` 配置 |
| **IDE 使用证明** | `events` 流传输 `ide-use` / `ide-use-accepted`；连接注销时向曾获准环境发布瞬时 `ide_connection_ended` 触发旧代次数据流释放 |
| **文件授权与 P2P 信令** | `events` 流传输 `file-grant`（`upload` / `read`）→ `file-grant-result` 与 WebRTC `p2p-offer` / `p2p-answer` 信令帧；`space_access` 或环境删除通知触发异步复核，活动文件授权另按 **30 秒**固定延迟复核。失权或账号停用触发撤销，Daemon 按撤销消息或本地租约到期关闭活动流 |

### 直授变化后该刷新什么？

[直授服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/DirectShareService.java)在授予、撤销、退出或受领人更新 Agent CLI 选择时通知双方回读 `assets`。这不是 `workbench-tabs` 布局变更，也不携带目录增量。每次建立 `assets` 订阅时，Server 在确认帧后立即发送一次 `changed`。浏览器先订阅资产、再订阅目录，随后建立的目录基线已覆盖这次初始提示。后续收到资产变更提示或 `resync` 时，浏览器重新订阅已打开的空间目录，从新快照取得分支的 `canCompare`。检查[工作台资产刷新](../../../client/web/src/app/SpaceRoute.tsx)时，区分列表里的配置上限和[本人有效权限](http-boundary-spec.md#工作台可用资产与-agent-权限)。

同一次变化还发布 Server 内部的 `space_access`，触发订阅、文件授权和 IDE 使用权复核。收到通知不等于失权：例如退出空间本身不会撤销本人获授的环境。

### 排队期间失权怎么办？

每隔 59 秒检查登录和订阅权限。`space_access` 通知与监听重连另触发复核，不推迟周期检查。查权抛出异常时以 `SEND_FAILED` 终止事件流，不等同于确认登录过期。

[发送器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/EventStreamSender.java)取出队首帧后，在写入前执行[订阅权限复核](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/ClientEventSubscriptions.java)。查权和写入中的帧仍占队列配额。查权期间若订阅已替换则丢弃旧帧，权限修订号变化则重新检查；已交给传输的数据不能收回。

- 分支、执行树、空间和目录按资源复核。失权移除订阅，丢弃尚未交付的受保护帧并返回 `RESOURCE_NOT_FOUND`。
- `actor-threads` 和 `interactions` 的执行根提示按根复核；单根不可见只丢弃该提示。`spaces`、`environments`、`workbench-tabs`、`assets`、`schedules` 没有逐帧资源查权。

## 授权与信令帧

以下请求用 `type` 区分。空间、环境、会话、Thread 和 `receiptId` 为规范正十进制字符串；`requestId`、`operationId`、`createKey`、`signalId`、`daemonInstanceId`、`browserSessionId`、`viewId`、`claimId` 为规范 UUID。字段集由[事件编解码器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/EventFrameCodec.java)校验。

- `file-grant` 必填 `mode`、`requestId`、`spaceId`、`operationId`、`publicKey`。`read` 另带 `receiptId`；`upload` 另带 `environmentId`、`cwd`，已有分支须同时提供 `sessionId` 和 `threadId`，创建会话或分支则只提供 `createKey`。两种目标不能混用。即使多个分支共用同一路径，上传回执也只能由绑定的目标消费。
- `file-grant-result` 回传 `requestId`。成功返回 `grant`，包含 `environmentId`、`daemonInstanceId`、`daemonPublicKey` 和 `p2p`（`null` 或含 `stunUrls`）。失败返回 `status`：环境离线 `OFFLINE`，回执过期 `EXPIRED`、不可用 `UNAVAILABLE`，元数据非法 `INVALID_METADATA`，其他拒绝 `DENIED`，内部失败 `FAILED`。
- `p2p-offer` 必填 `signalId`、`environmentId`、`daemonInstanceId`、`publicKey` 和 `offer`（UTF-8 最多 16 KiB）。`p2p-answer` 按 `signalId` 关联。此处和 `ide-use` 的公钥均为 32 字节、无填充 Base64URL。
- `ide-use` 提交 `browserSessionId`、`revision`（正十进制字符串）、`publicKey` 和完整 `views`（最多 64 项，`viewId` 不重复）。每项含 `environmentId`、`viewId`、`claimId`。已绑定项另带正十进制字符串 `bindingEpoch`；待绑定项改带 `action`：`create` 可带 `directory`，`resume` 必须带 `expectedDaemonInstanceId` 和 `expectedBindingEpoch`，`recover` 必须带 `originalClaimId`、`originalEventNodeId`、`originalConnectionId`，可另带预期实例或同时带预期实例和代次（不可只带代次）。
- 同一连接不能更换 `browserSessionId`。名单变化须递增 `revision`，同版本只接受相同内容；冲突返回 `IDE_USE_REJECTED`。接受或原样重发均返回 `ide-use-accepted`，带 `revision` 和待绑定项的 `intents[{viewId, claimId, intentRevision}]`。

## 参考文档

- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则
- [事件编解码测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/EventFrameCodecTest.java)：独立土耳其语 JVM 下订阅、退订与确认帧的协议名
- [浏览器多路复用测试](../../../client/web/src/platform/app-events/__tests__/mux-connection.test.ts)：只重置事件流时，浏览器换连接并恢复订阅
- [事件端点集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/ApplicationEventWebSocketEndpointIntegrationTest.java)：无通知时逐帧复核、成员变更时丢弃在途和排队数据
- [空间事件 PostgreSQL 集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/SpaceTreeProjectionPostgresIntegrationTest.java)：跨节点已提交变化与重连快照

---

上级：[Client 实时事件网关](client-events.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
