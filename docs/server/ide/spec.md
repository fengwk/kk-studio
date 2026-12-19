# IDE 规格契约

打开托管 IDE 要分别检查主站登录、视图绑定和数据流授权。主站发起开窗，独立 IDE 站点凭视图 Cookie 返回页面，浏览器与 Daemon 另凭 `ide-data` 授权传输实时数据。知道 `viewId` 不能代替其中任何一项。

## 独立 Origin 与身份限额

- **配置项**：`KK_STUDIO_IDE_ORIGIN` / `kk-studio.ide.origin`。
  - HTTPS 部署：要求与 Studio 主站**同站不同 hostname**（`topPrivateDomain()` 一致）；
  - LAN HTTP 部署：要求为**同主机不同端口**的局域网或回环地址；不满足时开窗返回 **409 `IDE_ORIGIN_UNAVAILABLE`**。
- **路径隔离**：IDE Origin 仅服务 `/ide-static/<codeServerVersion>/lib/vscode/**`（1 年 `immutable`，非 `GET/HEAD` 返回 **405**）与 `/ide/{environmentId}/{viewId}/**`（缺尾斜杠的 `/ide/{env}/{view}` 返回 **301** 重定向），拒绝其余路径与 WebSocket 升级（404）；主站 Origin 拒绝 `/ide/**` 与 `/ide-static/**`（404）。

### 视图标识与有效范围

| 身份 | 作用域与硬上限 |
| --- | --- |
| `browserSessionId` | 单浏览器标签页恢复身份（复制标签页经 BroadcastChannel 重生成），不作认证凭据 |
| `eventNodeId` / `connectionId` | 当前 `/ws/client` 事件连接坐标，用于核验实时使用意图 |
| `viewId` | 单 Daemon 进程内工作区视图（每进程最多 **64** 个，含预留与 `CLOSING`） |
| `claimId` | 单次冻结绑定操作标识（Daemon 缓存最近 **256** 条），用于幂等与对账 |
| `bindingEpoch` | 已提交绑定代次（正 int64，满足 `bindingEpoch <= revision`），换代即废止旧流与 Cookie |
| `environmentId` + `daemonInstanceId` | 定位环境和本次 Daemon 进程。Daemon 重启后，旧绑定与旧快照失效 |

## 控制协议与管理 API

- **9 类 Protobuf 命令**（定义于 [`ide.proto`](../../../server/platform/daemon-server/src/main/protocol/ide.proto)）：`OPEN_VIEW`、`CHANGE_DIRECTORY`、`FOCUS_TERMINAL`、`OPEN_ATTACHMENT`、`COLLAPSE_MOBILE`、`CLOSE_VIEW`、`RELEASE_CONNECTION`、`REVOKE_VIEW_ACCESS`、`LIST_VIEWS`。
- **路径口径**：三端统一校验非空合法 Unicode、≤ **4096 码点**、禁止 C0 / DEL / C1 控制字符。
- **扩展桥接协议**：凭 `(viewId, bindingEpoch, hostId)` 鉴权。旧 epoch 及同 epoch 最近 **256** 个退役 host 重连均返回 **`410 stale_epoch`**。单体上限 `bridgeMaxBodyBytes = 8 MiB`、`bridgeMaxSnapshotDocuments = 256`。

**视图管理 HTTP 接口**（统一前缀 `/api/ide/environments/{id}/views`）：

| 相对接口 | 核心语义与限额 |
| --- | --- |
| `GET`（无后缀） | 只读列出当前用户已确认归属的窗口摘要（`viewId`、`directoryName`、`state`、`releaseDeferred`），不启动 code-server |
| `PUT /{viewId}` | `action: create / resume / recover`；确认 `OPEN` 可进入后签发一次性 bootstrap 票据与 `ide-data` grant |
| `PUT /{viewId}/directory` | 切换受管目录（`bridgeCommandTimeout = 20s`）；新 host 确认后落盘 `.code-workspace` |
| `POST /{viewId}/focus-terminal` | 聚焦或创建视图内终端 |
| `POST /{viewId}/attachments/{sessionId}/{resourceId}` | 校验空间成员、Session Blob 持有边与正引用后，以只读虚拟文档打开 UTF-8 文本（`text/*`、JSON/XML/YAML，≤ **64 KiB**），返 204 |
| `POST /{viewId}/apply-mobile-layout` | 折叠原生侧栏与面板（不改用户设置） |
| `POST /{viewId}/close` | `discard=false` 走原生保存确认；`discard=true` 经确认强制关闭 |

开窗前先在 `/ws/client` 的 `events` 流上发 `ide-use`，登记 `{browserSessionId, publicKey, revision, views[]}`，等待 `ide-use-accepted(intents[])`。这是使用意图的确认，不是开窗成功回执。

## 结构化错误与状态对账

`DIRTY` 与 `IDE_CLOSE_CANCELLED` 映射为 **400 `validation`**，失权撤权为 **403 `CHAT_SPACE_ACCESS_REVOKED`**，其余冲突或不可用统一映射为 **409**：

| Reason | HTTP | 语义与客户端动作 |
| --- | --- | --- |
| `DIRTY` / `IDE_CLOSE_CANCELLED` | 400 | 切目录前有未保存修改 / 用户取消关闭确认；保持原视图与绑定 |
| `IDE_ORIGIN_UNAVAILABLE` / `IDE_GRANT_UNAVAILABLE` | 409 | 独立源配置不合规 / Daemon grant 失败；提示配置或重试 |
| `DAEMON_NOT_READY` / `IDE_UNAVAILABLE` | 409 | 无 READY 代次或 Daemon/证明暂不可达；待 READY 后按原意图重试 |
| `VIEW_GONE` / `VIEW_OWNED_BY_OTHER_SESSION` | 409 | 视图不存在或换代 / 归属其他标签页；废弃旧凭据或另开新视图 |
| `STALE_BINDING` / `CLAIM_CONFLICT` / `IDE_CONFLICT` | 409 | 代次过期、同 claim 参数漂移或跨节点冲突；纯读快照对账 |
| `IDE_CAPACITY_EXCEEDED` / `VIEW_IN_USE` | 409 | 达 64 视图上限 / 原连接尚未释放；退避重试或另开视图 |
| `IDE_OUTCOME_UNKNOWN` / `IDE_CLEANUP_FAILED` | 409 | 命令已发但结果未知 / 清理未完成；只读对账不重放 |
| `IDE_CONTROL_UNAVAILABLE` / `IDE_PROTOCOL_ERROR` / `IDE_UNAUTHORIZED` | 409 | 无控制通道（可显式强关）/ 快照违反不变量 / 集群内部 HMAC 401 |

## 会话 Cookie、续期与在途复核

- **Bootstrap 一次性跳转与 Cookie**：签发 **30 秒**一次性 HMAC 票据；`GET /ide/{env}/{view}/__ide/bootstrap?token=...` 核验后写入视图级 `kk_ide_session` Cookie（`Path=/ide/{env}/{view}/`、`Max-Age=43200` 即 12 小时、`HttpOnly; SameSite=Strict`，HTTPS 加 `Secure`）并 303 跳转工作区。
- **跨源探测与自动续期**（`GET / POST /ide/{env}/{view}/__ide/session`）：
  - 强制单值 `Origin == studioOrigin` 且 `no-store`。页面可见期每 **10 秒** `GET` 探测，到期前约 **5 分钟** `POST` 续期 12 小时（切回标签页立即重探）。
  - 响应码语义：`200 {serverTime, expiresAt}`、`401`（会话失效）、`403 CHAT_SPACE_ACCESS_REVOKED`（撤权清 Cookie 卸载 iframe）、`409`（转绑定对账）、`503`（保留状态待重连）。
- **在途复核**：`ide-http` 在途流每 **5 秒**复核授权（硬截止 **10 秒**）。Server 每 **60 秒**以及在 `READY`、权限变更或环境删除时复核，续发或撤销 `ide-data` 授权。单次租期 **10 分钟**；Daemon 的控制连接断开时会清除授权、关闭对等会话，不能依赖剩余租期继续传输。
- **数据桥接**：浏览器 MessagePort（`kk-studio.ide.connect`）分块 ≤ **64 KiB**；托管 code-server 补丁在初次 remote-agent 握手遇断开时最多重试 **5** 次。

## 回收与撤权

撤权会阻止继续访问，但不能据此丢弃未保存的文件。视图租约（`viewLeaseDuration = 10m`）到期或撤权后，按以下条件回收视图；空闲停机参数为 `idleStopDuration = 1m`。

1. 到期或收到 `REVOKE_VIEW_ACCESS` 时，在视图锁内复核 `viewId`、`bindingEpoch`、状态与截止时间后进入 `CLOSING` 并排空本视图数据流（不阻塞其他视图）。
2. 仅满足以下两条件之一才执行资源回收：
   - 扩展桥接返回显式 `complete: true` 的干净快照，且无未保存或不可观察内容；
   - 全部与当前 `bindingEpoch` 匹配的未保存普通文件已作为完整备份原子落盘至 Daemon 数据目录 `ide/recovery/<viewId>.json`（默认配额 **16 MiB**）。
3. 含 untitled、虚拟文档、不可用路径、已关闭缓冲、超预算省略或缺 `complete` 字段一律视为不完整；桥接不可用或落盘失败时保留视图、容量占用与上一份有效备份（绝不以空数据覆盖可用备份），留待下次复查。Windows 不提供属主私有导出，未证明干净的视图仅延迟清理不自动回收。

## 跨节点 RPC 与测试入口

- **7 个视图命令 RPC**（发往 Owner 节点）：`ide.open-view`、`ide.change-directory`、`ide.list-windows`、`ide.focus-terminal`、`ide.open-attachment`、`ide.collapse-mobile`、`ide.close-view`。
- **3 个使用证明查询 RPC**（发往事件节点）：`ide.browser-use.claim-open-intent`、`ide.browser-use.find-exact-intent`、`ide.browser-use.active-bound-proofs`。
- **测试入口**：应用层测试位于 [`server/apps/ide/src/test`](../../../server/apps/ide/src/test/java/fun/fengwk/kkstudio/ide)，Web 控制器测试位于 [`server/web/src/test/.../web/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/ide)，跨节点与真实 code-server 端到端验收位于 [`server/web/src/test/.../web/environment/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide)，扩展宿主测试见 [`extension.test.cjs`](../../../environment/ide-extension/extension.test.cjs)。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[会话隔离与生命周期](session-and-isolation.md) · [IDE](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
