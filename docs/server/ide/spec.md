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
| `userId` / `environmentId` | 业务 ID，JSON 和 URL 使用规范的正 int64 十进制字符串，不允许前导零 |
| `browserSessionId` | UUID；单浏览器标签页恢复身份（检测到复制时重新生成），不作认证凭据 |
| `eventNodeId` / `connectionId` | UUID；当前 `/ws/client` 事件连接坐标，用于核验实时使用意图 |
| `viewId` | UUID；单 Daemon 进程内工作区视图（每进程最多 **64** 个，含预留与 `CLOSING`） |
| `claimId` | UUID；单次冻结绑定操作标识（Daemon 缓存最近 **256** 条），用于幂等与对账 |
| `bindingEpoch` | 已提交绑定代次（正 int64，满足 `bindingEpoch <= revision`），换代即废止旧流与 Cookie |
| `environmentId` + `daemonInstanceId` | 环境数字 ID 与进程 UUID。Daemon 重启后，旧绑定与旧快照失效 |

### 如何判断响应是否过期

- `ide-use.revision` 排序同一事件连接上的整份使用声明；`intentRevision` 标识其中某次开窗意图首次出现的位置。
- Daemon 实例内的快照 `revision` 排序视图状态。`bindingEpoch` 只标识当前绑定，切目录不换代。重绑时不能假设新代次等于旧代次加一。
- 同一 Daemon 实例的同一视图在本节点串行签发 `ide-data` 授权，等待 ACK 后再处理下一次签发。登记中已有更高的 `bindingEpoch` 时拒绝旧代次。收到已提交的环境删除通知后，节点仅在该环境没有本地 READY 实例时清除缓存快照。
- [重绑注册](../../../environment/internal/ide/view_open.go)待确认时，Daemon 暂停旧绑定访问。若 code-server 未直接确认，核对同一进程代次的原生视图清单：同一工作区的 `OPEN` 记录已是新代次则提交，仍是旧代次则解除待定并返回注册错误；无法核实则保留为 `CLOSING`、`cleanupFailed=true`，等待显式关闭。
- 共享文档的 `revision` 用于校验编辑所依据的内容，不可与上述任一版本比较。

## 控制协议与管理 API

- **8 类 Protobuf 命令**（定义于 [`ide.proto`](../../../server/platform/daemon-server/src/main/protocol/ide.proto)）：`OPEN_VIEW`、`CHANGE_DIRECTORY`、`COLLAPSE_MOBILE`、`CLOSE_VIEW`、`RELEASE_CONNECTION`、`REVOKE_VIEW_ACCESS`、`LIST_VIEWS`、`RECOVERY`。`LIST_VIEWS` 只用于 Server 向 Daemon 读取当前实例快照以对账和复核授权，不是面向用户的窗口清单。
- **目录校验**：目录非空白、合法 Unicode、≤ **4096 码点**、禁止 C0 / DEL / C1 控制字符。Daemon 要求宿主绝对路径，解析符号链接后须是可访问的现有目录，否则返回 `UNAVAILABLE`（HTTP 409 `IDE_UNAVAILABLE`）。
- **扩展桥接协议**：本地环回 HTTP 服务凭 Bearer secret 鉴权，并按 `(viewId, bindingEpoch, hostId)` 与工作区目录核对绑定。旧 epoch 及同 epoch 最近 **256** 个退役 host 重连均返回 **410**。单体上限 `bridgeMaxBodyBytes = 8 MiB`、`bridgeMaxSnapshotDocuments = 256`。

**视图管理 HTTP 接口**（统一前缀 `/api/ide/environments/{environmentId}/views`）仅操作具体视图，没有用户级列表 `GET`：

| 相对接口 | 核心语义与限额 |
| --- | --- |
| `PUT /{viewId}` | `action: create / resume / recover`；确认 `OPEN` 可进入后签发一次性 bootstrap 票据与 `ide-data` grant |
| `PUT /{viewId}/directory` | 切换受管目录（`bridgeCommandTimeout = 20s`）；扩展确认后落盘 `.code-workspace` |
| `POST /{viewId}/apply-mobile-layout` | 折叠原生侧栏与面板（不改用户设置） |
| `POST /{viewId}/close` | `discard=false` 走原生关闭流程，已同步的共享草稿无需另存；`discard=true` 请求强制关闭，受窗口状态限制 |

### 从登记到签发入口

**开窗登记**：先在 `/ws/client` 的 `events` 流上发 `ide-use`，登记 `{browserSessionId, publicKey, revision, views[]}`。公钥为 32 字节的无填充 base64url 编码；每条连接固定标签页，最多登记 64 个不重复的 `viewId`。每项带 `environmentId`、`viewId`、`claimId`，另在开窗意图和已绑定的 `bindingEpoch` 中二选一，只有后者可证明仍在使用。列表 `revision` 为正数，递增时整表替换，同版本同内容幂等，倒退或同版本不同内容拒绝。`ide-use-accepted.intents[]` 按 `viewId`、`claimId` 返回意图首次登记的 `intentRevision`，不表示开窗成功。

**开窗请求**：主站登录后，提交 `browserSessionId`、`eventNodeId`、`connectionId`、`claimId`、`intentRevision` 和 `action`。[环境使用权](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/SpaceAccess.java)要求用户和环境所有者均启用、环境未删除，且用户是所有者或当前直授受领人。不传协作空间 ID，不按成员资格或历史授权判断。视图及连接相关 UUID 使用规范格式，版本和代次用正十进制字符串。动作字段须与登记内容一致：

- `create`：可带 `directory`；未指定时工作区没有根目录，不默认打开宿主用户目录。
- `resume`：必填 `expectedDaemonInstanceId`、`expectedBindingEpoch`。成功时绑定代次必须前进。
- `recover`：必填 `originalClaimId`、`originalEventNodeId`、`originalConnectionId`，可指定预期实例，指定预期代次时必须同时指定实例。只查原绑定。连接已变时返回 `requiresResume=true`，不签发入口或授权，须再发 `resume`。

可直接进入时，Owner 等待 Daemon 确认数据授权并复核当前公钥后，返回 `entryUrl`、`daemonPublicKey` 和可选 `p2p`。切目录、折叠和关闭均需 `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`；核对未释放的绑定、用户、事件连接上的使用声明及当前环境使用权。切目录另需 `directory`，返回更新后的视图；折叠和关闭成功返回 204。

### 切目录和关闭

切目录先由扩展宿主确认目标（同一根目录无需重启），再写工作区文件、提交快照版本。迟到的确认须仍匹配 `OPEN` 视图、代次、操作 ID 和目标目录。持久化失败转入 `CLOSING`，再次关闭须 `discard=true`，否则返回 `IDE_CONTROL_UNAVAILABLE`。

对 `OPEN` 视图，桥接可用且未因结果未知允许强关时，直接强关返回 `BUSY`（HTTP 409 `IDE_UNAVAILABLE`）。桥接不可用时普通关闭返回 `IDE_CONTROL_UNAVAILABLE`，用户确认后可强关。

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
| `IDE_CONTROL_UNAVAILABLE` / `IDE_PROTOCOL_ERROR` / `IDE_UNAUTHORIZED` | 409 | 无控制通道（可显式强关）/ 快照违反不变量 / 集群握手被拒（401 或 403） |

## 会话 Cookie、续期与在途复核

- **宿主 HTTP 请求**：Owner 核验 Cookie 和访问权（失败 401）。非 GET/HEAD 必须精确匹配 IDE Origin。视图内路径须以 `/` 开头，禁止 `//`、反斜杠、点段及编码的点、斜杠、反斜杠或 NUL，违反返回 400；查询参数禁用 `folder`、`ew`，`workspace` 至多一次且须属于授权工作区，否则返回 403。无路由或隧道返回 503，隧道与授权对应的控制连接不一致返回 409。向 Daemon 转发时去除 Cookie、Authorization、Origin、Referer 和集群身份头，不向浏览器转发宿主的 Set-Cookie。
- **跨节点复用流（Mux）**：网关只额外携带单个视图会话 Cookie，不复制浏览器原始 Cookie 头；两端按[请求头规则](../../../server/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeDataHeaderPolicy.java)校验。请求体按流的结束标记 FIN 定界，不以转发请求包装器的 HTTP 内容长度定界。Owner 已提交响应后若处理失败，取消流，不发正常 FIN，避免把截断响应当成完整内容。
- **响应路径**：宿主返回的站内绝对路径 `Location` 改写到浏览器视图下；越界的 Service Worker 作用域收窄到视图根。
- **Bootstrap 一次性跳转与 Cookie**：签发 **30 秒**一次性 HMAC 票据；`GET /ide/{env}/{view}/__ide/bootstrap?token=...` 核验后写入视图级 `kk_ide_session` Cookie（`Path=/ide/{env}/{view}/`、`Max-Age=43200` 即 12 小时、`HttpOnly; SameSite=Strict`，HTTPS 加 `Secure`）并 303 跳转工作区。票据由 Owner 本地保存；非 GET 返回 405，票据无效、已消费或过期返回 410。
- **跨源探测与自动续期**（`GET / POST /ide/{env}/{view}/__ide/session`）：
  - 强制单值 `Origin == studioOrigin` 且 `no-store`。页面可见期每 **10 秒** `GET` 探测，到期前约 **5 分钟** `POST` 续期 12 小时（切回标签页立即重探）。
  - 响应码语义：`200 {serverTime, expiresAt}`、`401`（会话失效）、`403`（来源不符；若为 `ENVIRONMENT_ACCESS_REVOKED` 则清 Cookie、卸载 iframe）、`409`（转绑定对账）、`503`（保留状态待重连）。
- **在途复核**：`ide-http` 在途流每 **5 秒**复核授权（硬截止 **10 秒**）。Server 每 **60 秒**以及在 `READY`、权限变更或环境删除时复核，续发或撤销 `ide-data` 授权。单次租期 **10 分钟**；Daemon 的控制连接断开时会清除授权、关闭对等会话，不能依赖剩余租期继续传输。
- **数据桥接**：浏览器 MessagePort（`kk-studio.ide.connect`）分块 ≤ **64 KiB**；托管 code-server 补丁在初次 remote-agent 握手遇断开时最多重试 **5** 次。

## 共享文档操作

[文档服务](../../../environment/internal/ide/document_service.go)按实际视图、绑定代次、未到期的占用期限和 code-server 进程代次接纳连接。即使回收推迟，原占用期限届满仍切断文档流。下列错误是[文档协议](../../../environment/internal/ide/documents/protocol.go)响应码，不是管理 API 的 HTTP 状态。

### 从打开到保存

请求为 UTF-8 JSON，必填 `op` 和连接内不重复的 `id`（1–64 字节 ASCII），拒绝重复或多余字段。除 `list` 外都带 `path`：宿主绝对路径，须已清理、无 NUL、最多 `4 × 32767` 字节。打开后使用返回的规范路径。

| 操作 | 前置条件和结果 |
| --- | --- |
| `list` / `open` | 前者列出未保存路径；后者解析别名、订阅并返回当前文档。后续操作要求已订阅，否则 `UNAVAILABLE` |
| `edit` | 带 `revision`、完整 `text` 和 `edits`。每项 `{start,end,text}` 用 UTF-16 代码单元表示左闭右开范围，起点严格递增、不得重叠或切开代理对。应用结果必须等于完整正文，否则 `INVALID` |
| `save` | 带 `revision`。保存当前共享正文，不接受另传一份本地正文 |
| `disk` / `revert` | 先读磁盘正文和原始字节摘要 `digest`；确认采用磁盘版本时提交 `revision` 和该小写十六进制摘要。摘要已变则 `DISK_CHANGED`，不丢弃草稿 |
| `close` | 取消订阅，不保存、不删除未保存草稿 |

[Daemon](../../../environment/internal/ide/documents/hub.go)串行处理文档状态变更，约每秒检查订阅路径。修改前先刷新磁盘观察，再比较 `revision`（正 uint64 十进制字符串）。只有共享状态提交成功才确认变更并通知其他订阅者。未修改的文档可吸收身份明确、可读的外部更新。

### 冲突和保存失败

| 信号 | 判断与处理 |
| --- | --- |
| `STALE` | 文档版本已变，包括刚观察到的冲突变化。以返回的当前文档核对本地修改，不重放旧偏移量 |
| `DISK_CHANGED` | 版本匹配仍可能有磁盘冲突。可继续编辑草稿，但不能直接保存；先比较 `disk` 和草稿，保留所需修改再决定是否 `revert` |
| `UNSUPPORTED` | 非普通文件、文本无效或无法安全替换。改写内容要求文件可写、单硬链接且权限可保留 |
| `UNCERTAIN` | 先核对磁盘和草稿，不直接重试。[保存实现](../../../environment/internal/ide/documentstore/store.go)在同目录替换文件后才清理草稿，两步之间中断可能两份都在。最终检查与替换也不能阻止外部进程并发写入 |

### 文档预算

- 单份基线或草稿 ≤ **2 MiB**（含原有 UTF-8 字节序标记 BOM）；正文不带该标记，不归一化换行。每次最多 8192 个编辑项，替换文字合计 ≤ 2 MiB。`ide/documents` 已提交状态含检查点和元数据限 **64 MiB**，不计暂存空间。
- 文档中心最多 64 个客户端、64 条不同订阅路径、8 个在途请求。每客户端最多订阅 32 条路径、累计使用 16384 个请求 ID、同时处理 1 个请求，速率 40 次/秒、突发 80 次。单个请求或响应 ≤ **16 MiB**；请求超限返回 `LIMIT`。

## 回收与撤权

撤权会阻止继续访问，但不能据此丢弃未保存的文件。视图租约（`viewLeaseDuration = 10m`）到期或撤权后，按以下条件回收视图；空闲停机参数为 `idleStopDuration = 1m`。

1. Daemon 按本地时钟从绑定创建或最近一次匹配的 `ide-data` 授权生效时计时。到期时在视图锁内复核记录、代次、定时器版本、`OPEN` 状态和截止时间。撤权不等待到期：`REVOKE_VIEW_ACCESS` 对不存在或标签页、代次不符的视图不做修改；匹配时先禁止访问和续租、取消在途流，再等视图锁。两条路径均进入 `CLOSING`，排空本视图的流。
2. 仅满足以下两条件之一才执行资源回收：
   - 扩展桥接返回显式 `complete: true` 的干净快照，且无未保存或不可观察内容；
   - 全部与当前 `bindingEpoch` 匹配的未保存普通文件已作为完整备份原子落盘至 Daemon 数据目录 `ide/recovery/<viewId>.json`（默认配额 **16 MiB**）。
3. 含 untitled、虚拟文档、不可用路径、已关闭缓冲、超预算省略或缺 `complete` 字段一律视为不完整；桥接不可用或落盘失败时保留视图、容量占用与上一份有效备份。到期排空或备份失败且未撤权时，可退回 `OPEN`，至少 10 分钟后再检查回收；仅备份失败置 `releaseDeferred=true`。延后回收不延长原绑定的占用期限。撤权后排空或备份失败则停在 `CLOSING`，不恢复访问。Windows 不支持自动回收所需的持久备份，未证明干净的视图仅延迟清理不自动回收。

**快照证据**：扩展对当前绑定返回 `documents` 数组，最多 256 项。原生普通文件以 `{path, text}` 提交，已确认的共享脏文件以 `{path, revision}` 引用，两者互斥。路径必须是宿主绝对路径、无控制字符且不超过 4096 个 UTF-16 代码单元。共享引用使用规范路径和正十进制版本字符串；相同路径与版本的多个标签由扩展合为一项。未确认编辑不能凭另一个标签的引用视为已备份。

Daemon 只读核对共享草稿是否仍为允许访问的同一路径、同一版本且未保存。正文从共享存储读取，去除开头的 UTF-8 BOM，不改变换行，不向扩展返回正文。引用失效、重复路径或正文展开超限均无法形成完整备份。各项按 UTF-8 JSON 编码合计不得超过 `min(4 MiB, 恢复配额)`，落盘另计整份备份和目录配额。快照核验不恢复已撤销的访问权，也不保存或删除共享草稿。

**进程异常退出**：code-server 意外退出时，Daemon 将该进程的视图标为 `CLOSING`，停止计时、中止流并解除桥接和工作区绑定。确认进程组已停止后才释放失效视图；不能把这种退出当作已完成草稿备份。

## 视图备份恢复

`POST /api/ide/environments/{environmentId}/recovery` 使用主站登录态，不需要视图 Cookie、事件连接或活跃视图。每次请求由 [Owner](../../../server/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeViewService.java)检查环境使用权，以登录用户为 `actorId`。事务内锁定使用资格并投递 `RECOVERY`，事务外等 Daemon 回执，成功返回数据前再次检查使用权。失权返回 **404 `RESOURCE_NOT_FOUND`**，不撤销已执行的删除。

[控制协议测试](../../../server/platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolIdeRecoveryTest.java)区分备份和视图命令：`RECOVERY` 必带正数 `actor_id` 和 `recovery`，不能带视图绑定或 `discard`。成功回执的 `recovery` 不与错误或视图状态混用。协议内 `content` 是原始字节，Server 返回 HTTP JSON 时才转为 Base64。

[Daemon](../../../environment/internal/ide/recovery.go)在同一互斥锁下处理备份发布、列举、分块读取和比较后删除。备份的 `ActorID` 必须匹配调用者，`Environment` 必须匹配当前 Daemon 配置的 `Selector()`。每次发布生成新 UUID `version`，不使用绑定代次。强关只尽力抢救，可能没有备份；有工作目录时允许写入不完整记录，但不能用它替换已有完整记录。

请求体 `{cursor,key,version,document,offset,delete}`，前三项为非 null 字符串，中间两项为非负 int32，末项为布尔值。`key` 和非空 `cursor` 使用返回的目录项名 `<viewId>.json` 或 `.<viewId>.prior`（回滚副本），不接受宿主路径。响应 **200** `{entries,cursor,path,content,more}`。

| 操作 | 请求约束 | 结果 |
| --- | --- | --- |
| 列举 | `key=version=""`，`document=offset=0`，`delete=false`，首页 `cursor=""` | 按键名升序取严格大于游标的至多 64 条 `entries[{key,version,createdAt,complete,documents}]`。时间为 UTC RFC3339Nano，`documents` 为文档数。跳过不可读、归属不符或版本无效的记录。满页返回末键，续查直到游标为空；目录不存在按空页处理 |
| 读取 | `cursor=""`，带原 `key`、`version`，`delete=false`；`document` 从 0 起，小于文档数且 ≤ 255；`offset` 不超过正文总字节数 | `path` 为原路径，`content` 为至多 256 KiB 原始字节的标准 Base64。`more=true` 时按解码字节数推进偏移，沿用同一版本。Web 流式解码 UTF-8，累计超过 16 MiB 或非末块为空时报错 |
| 删除 | `cursor=""`，带原 `key`、`version`，`delete=true`，`document=offset=0` | 只移除匹配的整条目录项，不动原工作区文件和共享草稿；结果不明时重查列表 |

首次列举可提交 `{"cursor":"","key":"","version":"","document":0,"offset":0,"delete":false}`。空页且游标为空表示没有更多可见记录，不说明其他账号是否有备份。

Server 对非空键和游标中的 ID 及非空版本检查 `[0-9a-f-]{36}`，格式或操作组合不合法返回 **400**。Daemon 读取和删除还要求规范 UUID。记录不存在、非本人、环境或版本不符、读取越界均返回 **409 `IDE_UNAVAILABLE`**。重新列举核对，不拼接不同版本的内容。

## 跨节点 RPC 与测试入口

### 按调用方向核对预算

跨节点远程调用（RPC）的请求预算按序列化字节计，除 `ide.recovery` 响应上限为 **512 KiB** 外，其余响应上限均为 **64 KiB**。

| 目标 | 操作 | 请求上限 | 超时 |
| --- | --- | --- | --- |
| [Owner](../../../server/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/IdeNodeRpc.java) | `ide.open-view`、`ide.change-directory` | 32 KiB | 30 秒 |
| Owner | `ide.collapse-mobile`、`ide.close-view`、`ide.recovery` | 16 KiB | 30 秒 |
| [事件节点](../../../server/ide/src/main/java/fun/fengwk/kkstudio/ide/browser/IdeBrowserUseRpc.java) | `ide.browser-use.claim-open-intent` | 64 KiB | 5 秒 |
| 事件节点 | `ide.browser-use.find-exact-intent`、`ide.browser-use.active-bound-proofs` | 16 KiB | 5 秒 |

开窗和切目录在 16 KiB 元数据之外预留 `4096 × 4` 字节给 UTF-8 路径。能通过 RPC 不代表目录合法：4097 码点仍须拒绝。视图 RPC 请求超限映射为参数错误，响应超限或无效为 `IDE_UNAVAILABLE`。

[Owner 等待 Daemon](../../../server/ide/src/main/java/fun/fengwk/kkstudio/ide/daemon/IdeCommandCaller.java)默认 30 秒，**普通关闭 `discard=false` 例外**：由 Daemon 决定何时结束，允许等待原生提示。跨节点关闭仍有 RPC 期限，普通关闭和强关超时均按是否已接纳区分：未接纳为 `IDE_UNAVAILABLE`，已接纳为 `IDE_OUTCOME_UNKNOWN`。跨节点 HTTP 转发另计建流 10 秒、请求期限 5 分钟。

### 按现象定位回归

- **远端开窗失败**：先区分目录校验和传输预算。[集群客户端测试](../../../server/ide/src/test/java/fun/fengwk/kkstudio/ide/cluster/IdeClusterClientTest.java)覆盖四字节字符构成的 4096 / 4097 码点目录与关闭超时。
- **页面仍在但编辑中断**：分别检查会话探测和当前代次的使用证明。[租约测试](../../../server/ide/src/test/java/fun/fengwk/kkstudio/ide/view/IdeLeaseCoordinatorTest.java)区分证明缺席和撤权失败；单视图失败不应跳过后续视图。
- **切目录时断线**：对照[连接释放与目录确认的两种顺序](../../../environment/internal/ide/service_close_regression_test.go)；重绑期间释放或撤权见[绑定生命周期测试](../../../environment/internal/ide/service_binding_lifecycle_test.go)。
- **同伴看到修改但文件没变**：先确认是 `edit` 还是 `save`。[文档中心测试](../../../environment/internal/ide/documents/hub_test.go)覆盖并发版本竞争与外部改写；[真实工作台验收](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeSharedDocumentsProductionChainAcceptanceTest.java)验证同伴保存、重启恢复及重开不写盘；[回收测试](../../../environment/internal/ide/service_draft_recovery_test.go)验证撤权后读取备份证据。
- **备份不可见或读取失败**：[恢复链路测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeRecoveryControlChainTest.java)覆盖本人隔离、撤权与重新授权、版本变化、分页、跨块字符以及删除不改原文件。
- **测试入口**：应用层测试位于 [`server/ide/src/test`](../../../server/ide/src/test/java/fun/fengwk/kkstudio/ide)，Web 控制器测试位于 [`server/web/src/test/.../web/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/ide)，跨节点与真实 code-server 端到端验收位于 [`server/web/src/test/.../web/environment/ide`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/environment/ide)，扩展宿主测试见 [`extension.test.cjs`](../../../environment/ide-extension/extension.test.cjs)。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[会话隔离与生命周期](session-and-isolation.md) · [IDE](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
