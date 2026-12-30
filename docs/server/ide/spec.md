# IDE 规格契约

打开托管 IDE 要分别检查主站登录、视图绑定和数据流授权。主站发起开窗，独立 IDE 站点凭视图 Cookie 返回页面，浏览器与 Daemon 另凭 `ide-data` 授权传输实时数据。知道 `viewId` 不能代替其中任何一项。

## 独立 Origin 与身份限额

- **配置项**：`KK_STUDIO_IDE_ORIGIN` / `kk-studio.ide.origin`。
  - HTTPS 部署：要求与 Studio 主站**同站不同 hostname**（`topPrivateDomain()` 一致）；
  - LAN HTTP 部署：要求**同主机不同端口**。主机名不含 `.`，或以 `.localhost`、`.local`、`.lan`、`.home`、`.internal` 结尾时通过 LAN 判断；其余 IP 须为回环、链路本地或站点本地地址。未配置或不满足对应部署条件时开窗返回 **409 `IDE_ORIGIN_UNAVAILABLE`**。若 IDE Origin 的主机是 `127.0.0.1`，主站也要用 `127.0.0.1` 访问，`localhost` 不是同一 hostname。
- **路径隔离**：IDE Origin 仅服务 `/ide-static/<codeServerVersion>/lib/vscode/**`（1 年 `immutable`，非 `GET/HEAD` 返回 **405**）与 `/ide/{environmentId}/{viewId}/**`（缺尾斜杠的 `/ide/{env}/{view}` 返回 **301** 重定向），拒绝其余路径与 WebSocket 升级（404）；主站 Origin 拒绝 `/ide/**` 与 `/ide-static/**`（404）。

### 视图标识与有效范围

| 身份 | 作用域与硬上限 |
| --- | --- |
| `userId` / `environmentId` / `chatSpaceId` | 业务 ID，JSON 和 URL 使用规范的正 int64 十进制字符串，不允许前导零；`chatSpaceId` 省略或为 null 表示个人范围 |
| `browserSessionId` | UUID；单浏览器标签页恢复身份（检测到复制时重新生成），不作认证凭据 |
| `eventNodeId` / `connectionId` | UUID；当前 `/ws/client` 事件连接坐标，用于核验实时使用意图 |
| `viewId` | UUID；单 Daemon 进程内工作区视图（每进程最多 **64** 个，含预留与 `CLOSING`） |
| `claimId` | UUID；单次冻结绑定操作标识（Daemon 缓存最近 **256** 条），用于幂等与对账 |
| `bindingEpoch` | 已提交绑定代次（正 int64，满足 `bindingEpoch <= revision`），换代即废止旧流与 Cookie |
| `environmentId` + `daemonInstanceId` | 环境数字 ID 与进程 UUID。Daemon 重启后，旧绑定与旧快照失效 |

## 控制协议与管理 API

- **7 类 Protobuf 命令**（定义于 [`ide.proto`](../../../server/platform/daemon-server/src/main/protocol/ide.proto)）：`OPEN_VIEW`、`CHANGE_DIRECTORY`、`COLLAPSE_MOBILE`、`CLOSE_VIEW`、`RELEASE_CONNECTION`、`REVOKE_VIEW_ACCESS`、`LIST_VIEWS`。`LIST_VIEWS` 只用于 Server 向 Daemon 读取当前实例快照以对账和复核授权，不是面向用户的窗口清单。
- **目录校验**：目录非空白、合法 Unicode、≤ **4096 码点**、禁止 C0 / DEL / C1 控制字符。Daemon 要求宿主绝对路径，解析符号链接后须是可访问的现有目录，否则返回 `UNAVAILABLE`（HTTP 409 `IDE_UNAVAILABLE`）。
- **扩展桥接协议**：本地环回 HTTP 服务凭 Bearer secret 鉴权，并按 `(viewId, bindingEpoch, hostId)` 与工作区目录核对绑定。旧 epoch 及同 epoch 最近 **256** 个退役 host 重连均返回 **410**。单体上限 `bridgeMaxBodyBytes = 8 MiB`、`bridgeMaxSnapshotDocuments = 256`。

**视图管理 HTTP 接口**（统一前缀 `/api/ide/environments/{environmentId}/views`）仅操作具体视图，没有用户级列表 `GET`：

| 相对接口 | 核心语义与限额 |
| --- | --- |
| `PUT /{viewId}` | `action: create / resume / recover`；确认 `OPEN` 可进入后签发一次性 bootstrap 票据与 `ide-data` grant |
| `PUT /{viewId}/directory` | 切换受管目录（`bridgeCommandTimeout = 20s`）；新 host 确认后落盘 `.code-workspace` |
| `POST /{viewId}/apply-mobile-layout` | 折叠原生侧栏与面板（不改用户设置） |
| `POST /{viewId}/close` | `discard=false` 走原生关闭流程，已同步的共享草稿无需另存；`discard=true` 请求强制关闭，受窗口状态限制 |

**开窗登记**：先在 `/ws/client` 的 `events` 流上发 `ide-use`，登记 `{browserSessionId, publicKey, revision, views[]}`。公钥为 32 字节的无填充 base64url 编码；每条连接固定标签页，最多登记 64 个不重复的 `viewId`。每项带 `environmentId`、`viewId`、`claimId`，另在开窗意图和已绑定的 `bindingEpoch` 中二选一，只有后者可证明仍在使用。列表 `revision` 为正数，递增时整表替换，同版本同内容幂等，倒退或同版本不同内容拒绝。`ide-use-accepted.intents[]` 按 `viewId`、`claimId` 返回意图首次登记的 `intentRevision`，不表示开窗成功。

**开窗请求**：主站登录后，提交 `browserSessionId`、`eventNodeId`、`connectionId`、`claimId`、`intentRevision` 和 `action`。可带 `chatSpaceId` 指定协作空间，否则按个人范围检查。用户和环境所有者须启用、环境未删除。个人范围仅限自有环境；空间范围须有成员资格，且环境自有或由所有者共享至该空间。视图及连接相关 UUID 使用规范格式，版本和代次用正十进制字符串。动作字段须与登记内容一致：

- `create`：可带 `directory`；未指定时工作区没有根目录，不默认打开宿主用户目录。
- `resume`：必填 `expectedDaemonInstanceId`、`expectedBindingEpoch`，不得改授权范围。成功时绑定代次必须前进。
- `recover`：必填 `originalClaimId`、`originalEventNodeId`、`originalConnectionId`，可指定预期实例，指定预期代次时必须同时指定实例。只查原绑定。连接已变时返回 `requiresResume=true`，不签发入口或授权，须再发 `resume`。

可直接进入时，Owner 等待 Daemon 确认数据授权并复核当前公钥后，返回 `entryUrl`、`daemonPublicKey` 和可选 `p2p`。切目录、折叠和关闭均需 `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`；核对未释放的绑定、用户、事件连接上的使用声明及原范围使用权。切目录另需 `directory`，返回更新后的视图；折叠和关闭成功返回 204。

**切目录和关闭**：切目录先由扩展宿主确认目标，再写工作区文件、提交快照版本。迟到的确认须仍匹配 `OPEN` 视图、代次、操作 ID 和目标目录。持久化失败转入 `CLOSING`，再次关闭须 `discard=true`，否则返回 `IDE_CONTROL_UNAVAILABLE`。对 `OPEN` 视图，桥接可用且未因结果未知允许强关时，直接强关返回 `BUSY`（HTTP 409 `IDE_UNAVAILABLE`）。桥接不可用时普通关闭返回 `IDE_CONTROL_UNAVAILABLE`，用户确认后可强关。

## 结构化错误与状态对账

主站控制请求参数非法返回 **400**；环境使用权检查不通过或绑定已知属于其他用户时返回 **404 `RESOURCE_NOT_FOUND`**。独立源会话接口的撤权响应见下节。

| Reason | HTTP | 语义与客户端动作 |
| --- | --- | --- |
| `DIRTY` / `IDE_CLOSE_CANCELLED` | 400 | 切目录前有未保存修改 / 用户取消关闭确认；保持原视图与绑定 |
| `IDE_ORIGIN_UNAVAILABLE` / `IDE_GRANT_UNAVAILABLE` | 409 | 独立源配置不合规 / Daemon grant 失败；提示配置或重试 |
| `DAEMON_NOT_READY` / `IDE_UNAVAILABLE` | 409 | 无 READY 代次或 Daemon/证明暂不可达；待 READY 后按原意图重试 |
| `VIEW_GONE` / `VIEW_OWNED_BY_OTHER_SESSION` | 409 | 视图不存在或换代 / 归属其他标签页；废弃旧凭据或另开新视图 |
| `STALE_BINDING` / `CLAIM_CONFLICT` / `IDE_CONFLICT` | 409 | 代次过期、同 claim 参数漂移或跨节点冲突；纯读快照对账 |
| `IDE_CAPACITY_EXCEEDED` / `VIEW_IN_USE` | 409 | 达 64 视图上限 / 其他连接的绑定未释放且未到期；退避重试或另开视图 |
| `IDE_OUTCOME_UNKNOWN` / `IDE_CLEANUP_FAILED` | 409 | 命令已发但结果未知 / 清理未完成；只读对账不重放 |
| `IDE_CONTROL_UNAVAILABLE` / `IDE_PROTOCOL_ERROR` / `IDE_UNAUTHORIZED` | 409 | 无控制通道（可显式强关）/ 快照违反不变量 / 集群内部 HMAC 401 |

## 会话 Cookie、续期与在途复核

- **宿主 HTTP 请求**：Owner 核验 Cookie 和访问权（失败 401）。非 GET/HEAD 必须精确匹配 IDE Origin。视图内路径须以 `/` 开头，禁止 `//`、反斜杠、点段及编码的点、斜杠、反斜杠或 NUL，违反返回 400；查询参数禁用 `folder`、`ew`，`workspace` 至多一次且须属于授权工作区，否则返回 403。无路由或隧道返回 503，隧道与授权对应的控制连接不一致返回 409。向 Daemon 转发时去除 Cookie、Authorization、Origin、Referer 和集群身份头，不向浏览器转发宿主的 Set-Cookie。跨节点 Mux 请求体按流的 FIN 定界，不以转发请求包装器的 HTTP 内容长度定界。
- **响应路径**：宿主返回的站内绝对路径 `Location` 改写到浏览器视图下；越界的 Service Worker 作用域收窄到视图根。
- **Bootstrap 一次性跳转与 Cookie**：签发 **30 秒**一次性 HMAC 票据；`GET /ide/{env}/{view}/__ide/bootstrap?token=...` 核验后写入视图级 `kk_ide_session` Cookie（`Path=/ide/{env}/{view}/`、`Max-Age=43200` 即 12 小时、`HttpOnly; SameSite=Strict`，HTTPS 加 `Secure`）并 303 跳转工作区。票据由 Owner 本地保存；非 GET 返回 405，票据无效、已消费或过期返回 410。
- **跨源探测与自动续期**（`GET / POST /ide/{env}/{view}/__ide/session`）：
  - 强制单值 `Origin == studioOrigin` 且 `no-store`。页面可见期每 **10 秒** `GET` 探测，到期前约 **5 分钟** `POST` 续期 12 小时（切回标签页立即重探）。
  - 响应码语义：`200 {serverTime, expiresAt}`、`401`（会话失效）、`403`（来源不符；若为 `CHAT_SPACE_ACCESS_REVOKED` 则清 Cookie、卸载 iframe）、`409`（转绑定对账）、`503`（保留状态待重连）。
- **在途复核**：`ide-http` 在途流每 **5 秒**复核授权（硬截止 **10 秒**）。Server 每 **60 秒**以及在 `READY`、权限变更或环境删除时复核，续发或撤销 `ide-data` 授权。单次租期 **10 分钟**；Daemon 的控制连接断开时会清除授权、关闭对等会话，不能依赖剩余租期继续传输。
- **数据桥接**：浏览器 MessagePort（`kk-studio.ide.connect`）分块 ≤ **64 KiB**；托管 code-server 补丁在初次 remote-agent 握手遇断开时最多重试 **5** 次。

## 回收与撤权

撤权会阻止继续访问，但不能据此丢弃未保存的文件。视图租约（`viewLeaseDuration = 10m`）到期或撤权后，按以下条件回收视图；空闲停机参数为 `idleStopDuration = 1m`。

1. Daemon 按本地时钟从绑定创建或最近一次匹配的 `ide-data` 授权生效时计时。到期时在视图锁内复核记录、代次、定时器版本、`OPEN` 状态和截止时间。撤权不等待到期：`REVOKE_VIEW_ACCESS` 对不存在或标签页、代次不符的视图不做修改；匹配时先禁止访问和续租、取消在途流，再等视图锁。两条路径均进入 `CLOSING`，排空本视图的流。
2. 仅满足以下两条件之一才执行资源回收：
   - 扩展桥接返回显式 `complete: true` 的干净快照，且无未保存或不可观察内容；
   - 全部与当前 `bindingEpoch` 匹配的未保存普通文件已作为完整备份原子落盘至 Daemon 数据目录 `ide/recovery/<viewId>.json`（默认配额 **16 MiB**）。
3. 含 untitled、虚拟文档、不可用路径、已关闭缓冲、超预算省略或缺 `complete` 字段一律视为不完整；桥接不可用或落盘失败时保留视图、容量占用与上一份有效备份。到期排空或备份失败且未撤权时，可退回 `OPEN`，至少 10 分钟后再检查回收；仅备份失败置 `releaseDeferred=true`。延后回收不延长原绑定的占用期限。撤权后排空或备份失败则停在 `CLOSING`，不恢复访问。Windows 不提供属主私有导出，未证明干净的视图仅延迟清理不自动回收。

**快照证据**：扩展对当前绑定返回 `documents` 数组，最多 256 项。原生普通文件以 `{path, text}` 提交，已确认的共享脏文件以 `{path, revision}` 引用，两者互斥。路径必须是宿主绝对路径、无控制字符且不超过 4096 个 UTF-16 代码单元。共享引用使用规范路径和正十进制版本字符串；相同路径与版本的多个标签由扩展合为一项。未确认编辑不能凭另一个标签的引用视为已备份。

Daemon 只读核对共享草稿是否仍为允许访问的同一路径、同一版本且未保存。正文从共享存储读取，去除开头的 UTF-8 BOM，不改变换行，不向扩展返回正文。引用失效、重复路径或正文展开超限均无法形成完整备份。各项按 UTF-8 JSON 编码合计不得超过 `min(4 MiB, 恢复配额)`，落盘另计整份备份和目录配额。快照核验不恢复已撤销的访问权，也不保存或删除共享草稿。

**进程异常退出**：code-server 意外退出时，Daemon 将该进程的视图标为 `CLOSING`，停止计时、中止流并解除桥接和工作区绑定。确认进程组已停止后才释放失效视图；不能把这种退出当作已完成草稿备份。

## 跨节点 RPC 与测试入口

- **超时**：视图命令 RPC 和 Daemon 控制命令默认各 30 秒，使用证明查询 RPC 5 秒；跨节点 HTTP 转发建流 10 秒，请求期限 5 分钟。
- **4 个视图命令 RPC**（发往 Owner 节点）：`ide.open-view`、`ide.change-directory`、`ide.collapse-mobile`、`ide.close-view`。跨节点关闭请求获接纳后若超时，返回 `IDE_OUTCOME_UNKNOWN`，普通关闭和强关均按是否已接纳区分超时结果。
- **3 个使用证明查询 RPC**（发往事件节点）：`ide.browser-use.claim-open-intent`、`ide.browser-use.find-exact-intent`、`ide.browser-use.active-bound-proofs`。
- **测试入口**：应用层测试位于 [`server/apps/ide/src/test`](../../../server/apps/ide/src/test/java/fun/fengwk/kkstudio/ide)，Web 控制器测试位于 [`server/web/src/test/.../web/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/ide)，跨节点与真实 code-server 端到端验收位于 [`server/web/src/test/.../web/environment/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide)，扩展宿主测试见 [`extension.test.cjs`](../../../environment/ide-extension/extension.test.cjs)。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[会话隔离与生命周期](session-and-isolation.md) · [IDE](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
