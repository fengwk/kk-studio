# IDE

IDE 让用户在独立 IDE origin 上打开某个 Environment 由 Daemon 托管的 code-server，每个视图有独立的受管 `.code-workspace`。未指定目录时以 `folders: []` 打开，用户在 VS Code 内选择目录；选择相同目录的多个视图仍然独立。Studio 管理视图与登录，IDE origin 承载静态工作台和视图 HTTP 路由。HTTPS 部署使用与 Studio 不同但同站的 hostname；LAN HTTP 使用同一主机的另一端口。通过 `KK_STUDIO_IDE_ORIGIN`（`kk-studio.ide.origin`）配置 [IDE 入口](../operations/deployment.md#studio-与-ide-origin)；配置不符合当前 Studio 源的要求时，开窗返回 `IDE_ORIGIN_UNAVAILABLE`。它是建立在平台之上的应用：[`apps/ide`](../../apps/ide/pom.xml) 持有 HTTP 入口、DTO、权威快照与跨节点转发；[Platform](platform.md) 提供节点 Mux 与 Daemon 连接；[Web](web.md) 组合应用；Daemon 侧见 [Environment Daemon](daemon.md)。

模块依赖 [Harness Environment](harness-environment.md)（能力契约）、[Platform](platform.md)（Daemon 连接与通道、集群节点注册与内部认证）与 [Common](common.md)，经 [`IdeAutoConfiguration`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/IdeAutoConfiguration.java) 装配。[`EnvironmentIdeController`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/http/EnvironmentIdeController.java) 接收浏览器控制请求；`IdeOwnerRouter` 将请求送到当前 Daemon owner，使用证明则在物理 WebSocket 所在的事件节点核验。通用集群设施由 Platform 装配，不依赖 IDE。IDE 控制消息使用 `capabilities` 流上协商启用的 `ide` 能力契约。注册协议版本、能力版本与 Daemon 发行版本分别管理。

## 身份与作用域

| 身份 | 生命周期与作用 |
| --- | --- |
| `browserSessionId` | 一个浏览器 tab 的 IDE 恢复会话身份；仅用于该 tab 的恢复线索，不是绕过认证的授权凭据。 |
| `eventNodeId` / `connectionId` | 当前 app-events WS；重连或刷新会变，用于证明当前页面连接的使用意图。 |
| `viewId` | 同一 Daemon 进程内的 workspace 资源；刷新复用，不因路由切换重建。 |
| `claimId` | 一次冻结的绑定操作，用于幂等与结果对账，不承担会话所有权。 |
| `bindingEpoch` | Daemon 已提交的绑定代次；新绑定废止旧网络流、旧命令与旧凭据。 |
| Environment + `daemonInstanceId` | 整个授权代际；进程变化时旧身份全部不可复用。 |

浏览器控制请求使用已认证的 `StudioPrincipal`，不接受调用方自报用户身份。打开时核验当前连接已 ACK 的意图和 Environment 使用权。没有指定 `chatSpaceId` 时只能用自有 Environment；指定时必须仍是该空间成员，使用自有或共享到该空间的 Environment。`chatSpaceId` 随 Daemon 视图绑定与权威快照保存，空值表示个人范围；切主后续期与撤权仍按原范围复核 `canUseEnv`，不能从浏览器证明恢复或扩大授权。已有窗口的动作核验用户、`browserSessionId`、Daemon 实例与绑定代次。数据面同样依赖当前已认证用户，并以 IDE cookie 的浏览器会话核对视图绑定；browserSessionId 只是 tab 恢复身份，不是认证凭据。owner 先核验用户归属和当前连接的意图，Daemon 在视图锁内裁决重绑：RESUME 必须匹配原用户、浏览器会话、`chatSpaceId`、Daemon 实例与精确旧 epoch。旧物理连接仍有效时，不同连接即使持有相同 `browserSessionId` 也收到 `VIEW_IN_USE`；owner 权威观察到旧事件连接结束并下发精确释放后，新连接可立即 RESUME 并生成新 epoch。结束通知不可达时仍按原租约到期。迟到 proof、释放或关闭只按原 connection/epoch 处理，不能续租、释放或撤销新绑定。旧 claim 或旧 epoch 的迟到结果也只能作用于精确旧代次，不能关闭、改目录或覆盖新绑定。

## 控制与数据路径

```mermaid
flowchart LR
  Page[Studio 页面]
  Frame[IDE iframe<br/>独立 IDE origin]
  Gateway[IDE HTTP 网关<br/>页面与宿主资源]
  Owner[Studio owner]
  Node[远端 owner 节点]
  Daemon[READY Daemon]
  CS[本机受管 code-server]
  Static[版本化共享工作台资源<br/>/ide-static/&lt;version&gt;/lib/vscode]

  Page -->|IDE API 与 ide-use proof| Owner
  Owner <-->|capabilities<br/>IDE_COMMAND / IDE_RESULT| Daemon
  Owner <-->|control<br/>GrantUpdate / GrantAck| Daemon
  Frame -->|HTTP /ide/...| Gateway
  Gateway -->|本地请求| Owner
  Gateway -->|远端 owner 的 ide-http 流| Node
  Owner -->|ide-http| Daemon
  Node -->|ide-http| Daemon
  Gateway -->|GET / HEAD 静态资源| Static
  Frame <-->|MessagePort| Page
  Page -->|ide-data Mux 流<br/>P2P 或 Relay| Daemon
  Daemon -->|loopback HTTP / WebSocket| CS
```

Studio 与 IDE 使用不同 origin；HTTPS 部署使用不同但同站的 hostname。IDE origin 提供版本化静态资源和受视图会话保护的 HTTP 页面/宿主资源请求。跨节点时，HTTP 请求经 `ide-http` Mux 流到当前 READY owner；`ide-http` 不承载工作台 WebSocket 数据连接。工作台的数据通道由 iframe 通过 `MessagePort` 请求 Studio 父页建立 `ide-data` 流，再经浏览器到 Daemon 的 P2P 或 Relay 连接接到本机 code-server。受管视图的这条数据连接不使用 VSDA；静态资源 staging allowlist 中仍保留 VS Code 的 `vsda/rust/web` 文件，不能据此把 VSDA 当成视图传输层。

首次从 `Idle` 或 `Connecting` 进入 `Relay` 时，浏览器不关闭任何流。Daemon 连接的稳定路线在 `Relay` 与 `P2P` 之间切换时，浏览器关闭该连接上仍走另一条路线的所有 `ide-data` 流。受管工作台的持久连接随后在新路线上重连。若 socket 在 remote-agent 初次握手期间关闭，受管 code-server 拒绝本次握手，工作台按初次连接流程重试，含首次在内最多尝试 5 次。

[`EnvironmentDaemonServer`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServer.java) 的 `requestIde` 沿用 Agent 调用准入（本节点持有 READY 连接、无更新在途、锁内复核数据库 READY 租约），登记一条在途调用，并把匹配 `invocationId` 的 `IDE_RESULT` 载荷原样交回。IDE 调用不进入 Agent journal，也不重放：确认未进入传输时返回 `DAEMON_NOT_READY`；递交过程中传输失败或连接代际关闭时以 `IDE_OUTCOME_UNKNOWN` 终结，调用方超时后 `abandonIde`，迟到回执不再改变权威快照。

[`IdeCommandTransport`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/daemon/IdeCommandTransport.java) 使用 Protobuf 生成的 [`IdeCommand`](../../platform/daemon-server/src/main/protocol/ide.proto) 与 [`IdeResult`](../../platform/daemon-server/src/main/protocol/ide.proto)。命令与回执都是严格形状，多余或缺失字段都是协议错误。下表成功回执均包含 `ok:true`；状态变更动作还携带同一提交点冻结的 `revision` 与 `views`。视图摘要可返回原 `chatSpaceId`（个人范围省略）及仅在连接释放后为真的 `bindingReleased`：

| action | 请求字段 | 成功回执 |
| --- | --- | --- |
| `OPEN_VIEW` | `viewId`、`browserSessionId`、`eventNodeId`、`connectionId`、`claimId`、`mode(CREATE/RESUME)`、`expectedBindingEpoch`、`expectedDaemonInstanceId`、可选 `chatSpaceId`、可选 `directory` | `viewId`、`browserSessionId`、`eventNodeId`、`connectionId`、`claimId`、`bindingEpoch`、可选 `directory`、`workspacePath`、`revision`、`views` |
| `CHANGE_DIRECTORY` | `viewId`、`browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`、`directory` | `revision`、`views[]`：目标视图的摘要包含 Daemon 确认的规范 `directory` |
| `FOCUS_TERMINAL` | `viewId`、`browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId` | `viewId` |
| `OPEN_ATTACHMENT` | 绑定字段、`attachmentId`、不超过 64 KiB 的 UTF-8 `attachmentText` | `viewId` |
| `COLLAPSE_MOBILE` | `viewId`、`browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId` | `viewId` |
| `CLOSE_VIEW` | `viewId`、`browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`、`discard` | `viewId`、`revision`、`views` |
| `RELEASE_CONNECTION` | `eventNodeId`、`connectionId`、`expectedDaemonInstanceId` | `revision`、`views`：精确释放此物理连接仍持有的视图绑定，不删除视图 |
| `REVOKE_VIEW_ACCESS` | `viewId`、`browserSessionId`、正 `bindingEpoch`、`expectedDaemonInstanceId` | `revision`、`views`：撤销精确绑定并按安全回收规则关闭视图 |
| `LIST_VIEWS` | 无 | `revision`、`views[]`：完整权威视图快照 |

失败回执只携带安全大写 `code` 与去敏 `message`，不把不同原因压成同一个错误。UUID 一律规范小写；Protobuf 的 `bindingEpoch` 是正 int64，`revision` 是非负 int64，HTTP 中均使用规范十进制字符串。`directory` 与 `workspacePath` 只接受 Daemon 确认的值，客户端输入永不进入摘要。

路径字段（`ideCommand.directory`、`ideResult.directory`、`ideResult.workspacePath` 与视图摘要中的同名字段）在 Studio 协议校验、IDE 入参校验与 Daemon(Go) 校验中使用同一口径：非空白、合法 Unicode、最多 4096 个码点（不按 UTF-16 单元计），且不含任何控制字符——C0、DEL 与 C1（U+0080–U+009F）全部拒绝。Studio 先行拒绝同一样本，不会出现 Studio 放行而 Daemon 以 `IDE_COMMAND` 校验失败终止命令的情形。

`OPEN_VIEW` 是唯一安装/恢复入口，内部明确分成“确保 view 资源”和“绑定当前连接”：create 必须携带 `expectedBindingEpoch=0`，resume 必须携带最后确认的正 epoch；两者都核对 `expectedDaemonInstanceId` 与相同的可空 `chatSpaceId`。同一已提交 claim 的完全相同请求返回同一绑定且不分配新 epoch，参数漂移为 `CLAIM_CONFLICT`；同一 owner 以不同 claim 对已有 view 再次 create 返回 `STALE_BINDING`，不会创建第二个 workspace。resume 不隐式创建视图、不改目录，也不占用新 view 容量；不同 `browserSessionId` 不得接管。只有原连接仍有效时不同连接才因互斥收到 `VIEW_IN_USE`；连接被精确释放后，同用户、同范围可用旧 epoch CAS 恢复原 view 并生成新 epoch。每个 Daemon 进程最多 64 个视图，创建预留与 CLOSING 同样占用容量。

Server 只从 `CHANGE_DIRECTORY` 回执的完整快照读取目标视图的目录，并核对原绑定；缺失或不完整的快照使调用不可用。
若该绑定已被更新快照取代，则返回 `STALE_BINDING`，不重新发布旧授权。

## 快照与 revision

Daemon 只维护一个 IDE revision 序列。create/resume 在原生注册前从同一序列提前分配候选 `bindingEpoch`；创建、绑定、目录变更、连接释放、撤权、关闭、进入 CLOSING 与到期删除等可见状态提交时再推进 revision。释放不改变 epoch、租约起点或工作台资源；仅匹配待提交的新连接时先记录释放，只有该绑定提交后才释放新 epoch，未提交则不触及原连接；`bindingReleased` 与 `chatSpaceId` 是快照内容，因此状态变化必须使用新 revision。允许 epoch 有间隙，当前绑定始终满足 `bindingEpoch <= revision`。revision 与 epoch 都限定在同一 Daemon 进程内。

OPEN/CHANGE_DIRECTORY/CLOSE/LIST_VIEWS 的可见状态回执提供 `{revision, views}`；错误若已改变 CLOSING 或其它可见状态，也携带完整的提交后快照。快照同步冻结当前已提交视图，不等待其它 view 的在途绑定，不把执行前旧列表包装成新 revision。`views` 按 `viewId` 排序，最多 64 项；摘要包含绑定作用域与可选的 `bindingReleased` 状态，但不包含票据、用户文件内容或心跳时间。相同 revision 必须对应相同内容，否则是协议错误。reservation 不在快照中，一个 view 的绑定 CAS 也不阻塞对其它 view 的同步读取。

[`IdeViewSnapshotStore`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeViewSnapshotStore.java) 是 Backend 唯一接受的权威快照缓存：同一 Daemon 进程只接受单调递增 revision，更大 revision 原子替换，更小 revision 不生效，相同 revision 内容漂移为 `IDE_PROTOCOL_ERROR`。新 Daemon 进程使用新的缓存代际，不跨 `daemonInstanceId` 比较 revision；迟到旧快照中的 absent view 不能删除新绑定。[`IdeBindings`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeBindings.java) 按 `(Daemon 身份, viewId)` 记录已确认的 `(userId, bindingEpoch)`。创建、换绑和只读对账都通过同一入口核对当前 READY 实例、已接受的精确 OPEN 绑定和用户证据；同一用户的 epoch 只能单调推进，窗口清单只使用与快照 epoch 一致的归属。随权威快照淘汰消失的视图和换代的 Daemon；owner 节点重启或切主后，本地没有用户绑定时，只能从视图登记的原物理连接的认证主体恢复归属。没有证据则拒绝访问，核验异常则返回 `IDE_UNAVAILABLE`；两者都不发起视图变更或签发新票据。若本地归属与原连接证据都已丢失，即使是同一 tab 也不能认领旧视图；用户可打开新的独立视图，旧视图仍按租约与草稿恢复规则处理。网关授权、绑定查询、容量与 bootstrap 校验都读取同一个已接受快照；[`IdeBrowserSessionRegistry`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeBrowserSessionRegistry.java) 只管理 cookie，[`IdeBootstrapTicketService`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeBootstrapTicketService.java) 只管理一次性票据。票据与 cookie 按完整 `(Daemon 身份, viewId, bindingEpoch)` 处理，旧 epoch 的回滚、清理或迟到回执不能撤销新 cookie/票据。cookie 登记在签发新 cookie 时回收已过期条目与同一 `(Daemon 身份, viewId)` 下更旧 `bindingEpoch` 的条目，条目数不随历史打开次数增长。

## 管理 API

| 接口 | 请求 / 结果 |
| --- | --- |
| GET `/api/ide/environments/{id}/views` | 当前账号在该 Environment 已确认归属的窗口摘要；只读，不启动 code-server |
| PUT `/api/ide/environments/{id}/views/{viewId}` | `action: create / resume / recover`、当前连接与已确认的意图；返回窗口绑定，能直接进入时附一次性入口 |
| PUT `/api/ide/environments/{id}/views/{viewId}/directory` | `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`、原生选择的目标目录；同目录不变更，否则经原生保存/不保存/取消确认后切换 |
| POST `/api/ide/environments/{id}/views/{viewId}/focus-terminal` | `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`；聚焦/创建该视图终端 |
| POST `/api/ide/environments/{id}/views/{viewId}/attachments/{sessionId}/{resourceId}` | `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`；在已绑定视图中打开经该 Session 授权的只读文本副本 |
| POST `/api/ide/environments/{id}/views/{viewId}/apply-mobile-layout` | `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId`；收起原生侧栏和面板，不更改用户设置 |
| POST `/api/ide/environments/{id}/views/{viewId}/close` | `browserSessionId`、`bindingEpoch`、`expectedDaemonInstanceId` 与显式 `discard`；正常关闭等待原生保存/不保存/取消，状态未知或不可达时才提供经确认的强制关闭 |
| 应用事件 WS `ide-use` | `browserSessionId`、标签页公钥 `publicKey`、同一连接内 usage 序号 `revision`、`views[]`；空列表分离全部，不表示确认销毁 |
| GET `/api/platform/environments/{id}/runtime` | owner 返回当前 `{revision,status}`；无本代 READY 快照时返回 unavailable |

`OPEN_ATTACHMENT` 校验本人视图绑定，并按 `sessionId` / `resourceId` 核对当前 ChatSpace 成员资格、Session 的 Blob 持有边和 Blob 的正引用数；跨节点时执行端也复核。视图本身不随空间成员关系转移，移除成员不会强关个人编辑器。只允许 `text/*` 或 JSON/XML/YAML 文本媒体类型，并要求 UTF-8，最多读取 64 KiB + 1 字节且受短读取截止时间约束；超限、NUL、无效 UTF-8 或不支持类型均拒绝，且只在 Daemon 确认成功后返回 204。Daemon 收到资源 UUID 与文本，不收到文件名或路径，因此附件只作为标注 UUID 的只读虚拟文档打开，不写入 workspace；命令不自动重试。

窗口清单只返回 `viewId`、`directoryName`（目录末段，未选目录时为 `null`）、`state`、`releaseDeferred`（安全回收已延后）。清单可以显示同一账号在其他标签页的窗口，不返回完整路径或入口凭据，也不授予接管权限。归属未确认的窗口不列出；管理员不能借此查看他人的窗口。

### 开窗与使用证明

浏览器先保存不可变的待确认操作，再通过 `/ws/client` 的 Mux `events` 流发送完整 `ide-use`：`{browserSessionId, publicKey, revision, views}`。`publicKey` 是该页面用于端到端连接的 X25519 公钥。每项带 `environmentId`、`viewId`、`claimId`；待绑定项还带下表中的 `action` 与对应输入，已绑定项改带 `bindingEpoch`。`ide-use-accepted` 确认 `revision`，并在 `intents` 中返回各意图的 `viewId`、`claimId`、`intentRevision`。浏览器持久化该意图序号后才发 PUT；首屏只等待一次 ACK 和一次 PUT，无前置 GET。绑定后的使用证明在后台提交，不阻塞 iframe 加载。

未持久化 `intentRevision` 时还没发 PUT；换连接或跨刷新恢复保留原 `action`、`viewId`、`claimId` 与目标输入，仅更新 `eventNodeId` / `connectionId` 重新登记 ACK。已持久化 `intentRevision`（含送 PUT 前写盘失败在内存保留的围栏）时跨连接只读 `recover`；已有 `recover` 即使尚未持久化新连接 ACK 也保留原操作标识，不降级。

PUT 使用路径中的 `viewId`，公共请求字段为 `browserSessionId`、`eventNodeId`、`connectionId`、`claimId`、`intentRevision` 和可选的 `chatSpaceId`；其余字段由 `action` 决定：

| action | 专用字段 | 行为 |
| --- | --- | --- |
| `create` | 可选 `directory` | 新建独立窗口；owner 固定本次 Daemon 实例并使用 epoch `0`。 |
| `resume` | `expectedDaemonInstanceId`、`expectedBindingEpoch` | 重绑已确认的窗口，不改目录或新建。 |
| `recover` | `originalClaimId`、`originalEventNodeId`、`originalConnectionId`；可选 `expectedDaemonInstanceId`，可单独提供；可选 `expectedBindingEpoch`，若提供必须同时提供实例 | 只读确认原 claim 的 `OPEN` 绑定，不发送 `OPEN_VIEW`。如提供实例或结果 epoch，均须精确匹配。 |

owner 向事件节点领取匹配本次连接、用户、意图和请求内容的打开许可。首次领取 `FIRST` 固定候选 Daemon 实例，只有 `create` 或 `resume` 的 `FIRST` 能发 `OPEN_VIEW`；同一许可的 `REPLAY` 仅对账。许可随物理连接和已接受意图存续，撤回、断线或核验不可达均不能取得新许可。

成功返回 Environment、view、浏览器会话、连接与 claim 标识，以及 `daemonInstanceId`、正 `bindingEpoch`、`state`、可空 `directory`、登记的绝对 `workspacePath` 和 `requiresResume`。可直接进入时，owner 为登记的标签页公钥安装连接和 `ide-data` 授权，确认后返回 `entryUrl`、`entryExpiresAt`、`daemonPublicKey` 及可选的 `p2p` 配置。`requiresResume=true` 时不返回可用入口。零根视图在控制协议中省略 `directory`；HTTP 的 epoch 与 revision 使用规范十进制字符串。

正常关闭由桥接调用工作台 `vscode.window.tabGroups.close`，等待原生保存/不保存/取消，不设固定命令超时；续租期间不会打断等待。用户取消以 `validation` / `IDE_CLOSE_CANCELLED` 返回，视图保持打开，也不触发外层放弃确认。已发送但未确认的关闭以 `IDE_OUTCOME_UNKNOWN` 返回，不视为原生退出成功；若等待因租约到期而结束，视图转入下文的安全回收判定。控制通道不可用时以 `IDE_CONTROL_UNAVAILABLE` 返回，用户可以显式确认强制关闭。强制关闭不伪装成原生退出成功，仍须取得 code-server 的资源清理证明。

Daemon 与托管 extension host 通过 `viewId`、`bindingEpoch` 和随机 `hostId` 建立 bridge 身份；前两个值只能来自 code-server 验证过的 managed-view context。旧 epoch 的连接由绑定围栏拒绝（410，`stale_epoch`）；同一 epoch 内，最近 256 个退役 host 重连也返回 410。超过上限只淘汰最早退役的记录，不拒绝新 host，也不影响当前 host；换代时清空旧 epoch 的宿主历史。工作区 folder 只用于同代目录切换的旧/目标候选对账，不参与身份判定。bridge ready 只表示控制流已连接，不等同于原生 view 已打开。code-server 的托管数据根为 `<Environment>/ide/code-server/runtime`，不改变进程全局 HOME/XDG/LOCALAPPDATA。

切换目录前，扩展先用原生关闭交互处理编辑器；取消或仍有无法确认的脏草稿时不变更根。工作台接受 folder 更新（包括零根加首根）不等于更新已经生效。原窗口在扩展生命周期内持续观察；只有实际看到唯一的目标根，才退出旧控制流并重载。若工作台自行替换窗口，原窗口无需重载。实际切换只由同一 `bindingEpoch`、注册了确切目标根的新 host 确认，然后 Daemon 更新受管 `.code-workspace` 文件和视图快照。

目录命令等待满 20 秒或请求方中断，只结束本次等待，不结束同代对账。每个 view 最多保留一个待确认意图；确认或明确否决前不发送新的切换命令，且在目录状态收敛前不能 resume 换代。刷新通过 `LIST_VIEWS` 读取最后提交的快照，不重放切换，也不以尚未更新的目录推断切换失败。确认后写入工作区或提交快照失败时保留 `CLOSING` 和最后提交的目录；不会自动丢弃窗口，强制关闭仍需用户显式确认。

## 结构化失败与结果对账

IDE 边界保留精确原因，所有本地/Daemon 错误都按已知 code 映射，不用 message 或 detail 正则猜测执行阶段：

| reason | 表达的事实 | 客户端行为 |
| --- | --- | --- |
| `DAEMON_NOT_READY` | 普通 IDE 命令确认未发送或当前无 READY 代次 | 等 READY 后按原意图恢复，不伪造已执行 |
| `VIEW_GONE` | 本代次资源不存在，或 Daemon 已换代 | 保留目录线索，明确提示重新打开，不用旧 epoch/token 复活 |
| `VIEW_OWNED_BY_OTHER_SESSION` | 不是当前 browserSession 的 view | 不抢占，用户可显式打开独立 view |
| `STALE_BINDING` | expected epoch、claim、实例或回执已过期 | 先纯读权威状态再对账 |
| `CLAIM_CONFLICT` | 同 claim 被用于不同操作 | 协议错误，不能自动重试 |
| `IDE_CAPACITY_EXCEEDED` | 创建容量不足 | 管理已有 view；已有 view 的 resume 不受此分支影响 |
| `DIRTY` | 切换目录前 Daemon 判定编辑器仍有未保存修改 | 不写工作区，等用户保存或放弃后再显式重试 |
| `VIEW_IN_USE` | RESUME 与当前绑定冲突，原窗口尚未释放 | 显示等待，按有上限的退避用新 claim 登记意图并重试；也可在同目录新开独立视图 |
| `IDE_UNAVAILABLE` | Daemon 侧 `UNAVAILABLE`/`BUSY` 拒绝，或使用意图查询不可达 | 保留当前绑定与真实原因，稍后按原意图重试，不视作已执行 |
| `IDE_OUTCOME_UNKNOWN` | 命令已发送但没有结果确认；目录操作意图仍在同代 bridge 中等待目标 host 对账 | 纯读对账，不重放命令；待目录状态收敛前不覆盖该意图 |
| `IDE_CLEANUP_FAILED` | 资源清理未完成，或已确认的目标目录未能持久化 | 保留 CLOSING 与容量，等待显式重试或人工处理 |
| `IDE_PROTOCOL_ERROR` | 回执或快照破坏协议不变量 | 失败本调用并保留上一个已接受快照，不自行修补 |
| `IDE_CLOSE_CANCELLED` | 用户在关闭视图或切换目录时取消原生确认 | 视图保持原绑定，不触发外层放弃确认 |
| `IDE_CONTROL_UNAVAILABLE` | 正常关闭未发送、没有控制通道，或目录持久化失败后无法正常关闭 | 保留 view，只有用户显式确认后才可强制关闭 |
| `IDE_UNAUTHORIZED` | 跨节点内部调用被目标节点以 401 `unauthorized` 拒绝（HMAC 或目标实例不匹配） | 不重试；先对账集群密钥与时钟 |
| `IDE_CONFLICT` | 目标节点返回 409 但未携带可识别 reason 的兜底映射 | 不自动重试，按失败回读权威快照 |

继续使用 Problem+JSON 与统一 `DomainException` HTTP 映射，不借 IDE 改全仓错误体系。409 本身不决定重试策略，reason 与确定的执行阶段才决定；网络断线或 5xx 只表示结果可能未知。`DIRTY` 与 `IDE_CLOSE_CANCELLED` 是 `validation`（400），其余结构化失败统一映射为 409。跨节点命令和使用证明分别在接收节点核对 READY owner 和事件连接身份。RPC 不重放命令；已接收的命令若失去回执，调用方按结果可能未知处理。

旧连接以 epoch N 发起的 `resume` 可能已提交到更高的 epoch M（不保证 M=N+1），但 HTTP 回执丢失。若物理连接未变，浏览器可按原 claim 与冻结意图重放相同 PUT；已领取的许可只允许通过 `REPLAY` 只读对账，不再次发送 `OPEN_VIEW`。若连接已换代，浏览器在新连接登记 `recover`，按原 claim、事件节点和连接只读核验结果。它只携带已知实例，不把旧输入 N 当成结果 epoch。确认绑定仍在旧连接时返回 `requiresResume=true`，浏览器再用结果的实例与 epoch M 显式 `resume` 新连接；若绑定已在当前连接，则直接签发入口票据。快照未找到窗口不证明命令未执行，不能重发创建；已换代的 Daemon 也不能用旧绑定恢复。

连接内只允许一个在途绑定操作。旧响应必须经过 claim、连接、实例与 epoch 复核，不能触发目录切换、终端新建等副作用。任何替代视图都必须由用户显式打开。

## 浏览器会话与数据面

iframe 在 IDE 源访问 `/ide/{environmentId}/{viewId}/`。管理 API 确认 OPEN 绑定后才返回 bootstrap 入口；浏览器消费一次性入口票据，获得 `kk_ide_session`，再以 303 跳转到该视图的 `/?workspace=<encoded>`。该 cookie 的 `Path` 限于视图基址，带 `HttpOnly` 和 `SameSite=Strict`，HTTPS 请求另加 `Secure`。Studio 登录使用 HTTPS 的 `__Host-studio_session` 或 HTTP 的 `studio_session`；当前名称出现多次时按未认证处理。IDE 会话绑定到 Studio 登录而不要求浏览器在独立 HTTPS hostname 发送 Studio cookie。

工作台静态资源通过 `/ide-static/<codeServerVersion>/lib/vscode` 提供，只允许 GET/HEAD；版本来自 App 打包的运行时清单。IDE 源与 Studio 源的路径分流及转发要求见[部署](../operations/deployment.md#studio-与-ide-origin)。

受管工作台启动和恢复编辑器时，只有自己的文档已获焦点才主动聚焦。后台窗格加载完成不会打断前台窗格的命令面板；用户点击后台窗格后，可直接使用该窗格的快捷键。

- 只有成功确认可直接进入的 OPEN 绑定才签发 bootstrap 票据。票据有效期 30 秒，绑定用户、Environment、Daemon 实例、`viewId`、`bindingEpoch` 与工作区路径；消费即删除，设置 Cookie 前还会复核已登录用户、当前实例和 OPEN 快照。
- `GET /ide/{environmentId}/{viewId}/__ide/session` 只探测；同一路径的 `POST` 才续期尚未过期的 `kk_ide_session`。浏览器以 `credentials: include` 调用 IDE origin，两个方法均要求恰好一个 `Origin`，且必须与该会话绑定的 Studio origin 完全一致；成功时 CORS 只允许这个精确 origin，并返回 `Access-Control-Allow-Credentials: true`，不使用通配 origin。GET 复核会话、视图、Daemon 代次与环境使用权但不续期；POST 还复核当前活动浏览器绑定证明，再次检查这些状态后续期。两者成功均返回 200 和 `{serverTime, expiresAt}`（Unix 毫秒），响应 `Cache-Control: no-store`；其他方法返回 405。POST 保持为简单 CORS 请求，不要求预检。会话期限为 12 小时；页面加载后及可见期间每 10 秒 GET 探测，按服务端时间在到期前约 5 分钟安排 POST 续期。确认失权返回 403 `CHAT_SPACE_ACCESS_REVOKED` 并注销 IDE cookie、卸载 iframe；会话暂不可用时可在原窗显式重试探测。续期不重载 iframe、不改变绑定 epoch，也不延长 Studio 登录或 Daemon 窗口租约。
- 视图 HTTP 请求须携带 bootstrap 建立的 `kk_ide_session`；owner 核对其用户、浏览器会话、Daemon 实例、OPEN 状态、绑定 epoch 和 workspace 与权威快照一致，并复核环境使用权。跨节点 HTTP 由目标 owner 节点处理，在途流继续复核路由、绑定和环境使用权；入口节点不把 Studio 登录 cookie 转发给 owner。

刷新复用当前标签页保存的 `browserSessionId`；新文档启动时用 BroadcastChannel 探测复制标签页，原页面回复后复制页生成独立身份并丢弃复制来的恢复记录。探测没有回复时照常启动；视图互斥始终由服务端按连接与 `bindingEpoch` 裁决。`pagehide` 尽力撤回使用证明、不关闭视图；从 BFCache 返回后沿用本页身份并重新核对绑定。

ChatSpace 内的视图（包括本人的环境）随恢复记录保存开窗空间。HTTP `create`、`resume`、`recover` 均携带该 `chatSpaceId`；`ide-use` 只登记连接所持有的视图和绑定意图。前端不从当前路由重新推断已有视图的授权作用域。

IDE 窗格不依赖 Web Locks 建立浏览器会话。普通 LAN HTTP 下核心工作台可用；Service Worker、Webview 和剪贴板读取需要可信 HTTPS 或 localhost。HTTP cookie 不按端口隔离：Studio 与 IDE 使用同一主机的不同端口时，主机级 cookie 会在这些端口间共享，LAN HTTP 不提供 HTTPS hostname 拓扑的 cookie 隔离。HTTPS 部署应为 IDE 配置与 Studio 不同的同站 hostname。复验入口见[真实链路验收](../operations/development-and-testing.md)。

owner 在 Daemon READY、访问资格通知及每 60 秒周期复核时，用 `LIST_VIEWS` 读取当前权威快照。对 OPEN 且未释放的绑定，owner 向原事件节点查询与 view、browser session、连接和 `bindingEpoch` 完全匹配的已认证使用证明，并按快照中的 `chatSpaceId` 与认证用户复核 `canUseEnv`。证明与权限均有效时，Studio 通过 grant registry 更新该主体的 connection grant 和对应 view/epoch 的 `ide-data` grant，并等待 Daemon 对 grant update 的 ACK 后才确认授权。grant 自 Daemon 应用时起有效 10 分钟；owner 每 60 秒重新核验并续发仍有效的 grant，10 秒内未收到 ACK 则本次请求不可用。登录会话注销会撤销该会话登记的 IDE grants；无法确认持有人不续权，确认失权则精确撤销绑定授权。授权撤销或过期会终止其准入的数据流。撤销绑定授权时，同一主体若还有其他流授权（含未被撤销且未超时的待确认新增条目），Studio 保留其连接授权与对应中继。到期视图回收仍遵循下节的安全证据规则。

### 回收与撤权

用户显式关闭仍走正常保存/不保存/取消与经确认的强制关闭；租约到期回收和已确认撤权后的系统关闭都以「已证明安全」为前提，而不是「先备份再关」。有效租约到期时，Daemon 先结束同一绑定中仍在等待确认的原生关闭命令，再取得视图键锁。在锁内复核当前 view 身份、`bindingEpoch`、状态与真实到期时刻后才提交 CLOSING，随后只排空该视图已有的数据流并再次复核，不等待也不影响其它 view。撤权按精确的 view、browser session 与 epoch 封闭访问及续租，再走同一排空和安全证明；证据不足时保留隔离的 CLOSING 视图与宿主资源，不恢复为可重绑的 OPEN，也不强制丢弃草稿。只有下列任一条成立才执行受管资源回收：快照明确报告完整且没有 dirty 或不可观察内容；或与当前 `bindingEpoch` 匹配的全部 dirty 普通文件文档已作为完整备份持久化成功。

完整性必须是显式事实，不能推断：dirty 的 untitled、虚拟文档、不可用路径、workbench 已关闭的镜像缓冲、无法观察的编辑器状态以及超出条数或字节预算的文档都记为省略，出现省略即不完整；缺少 `complete` 字段同样不算安全，只有明确的完整空快照才表示没有需要保留的草稿。干净快照不会用空数据覆盖上一条可用备份；显式强制关闭可以继续，但不完整的快照不会替换上一份有效的完整备份。

桥不可用、内容无法捕获、流排空失败、备份不完整或写入失败时都不调用管理器 `CloseView`，也不触发原生清理：视图与上一份可用备份原样保留，Daemon 在本机日志中报告延迟清理，允许重新绑定或续租，并且只在下一次租约到期时重新判断，不做立即重试。失败后的视图与容量占用是有意保留，不放宽证据换取容量。到期定时器在排定时捕获视图身份、`bindingEpoch` 与计时器代次，取消或重排使旧代次失效，已触发但未执行的旧回调在锁内复核令牌、epoch、状态与截止时刻后才允许关闭，因此同 epoch 续租与换代重绑都不会被过期回调回收。

以持久化备份为前提的回收只在备份可被操作者取回时才有意义：完整快照写入卡片数据目录的 `ide/recovery/<viewId>.json`，本地取回方式见 [本地 IDE 草稿恢复](../operations/environment-daemon.md#本地-ide-草稿恢复)。旧视图已回收时，打开新视图不会加载旧草稿。需要找回草稿时，请让 Daemon 宿主操作者按旧视图 ID 查找并导出备份，再比较并手动应用所需内容。Windows 不提供属主私有导出，因此 dirty 或不可证明干净的视图只延迟清理而不自动回收。正常关闭只有在资源退出得到确认后才删除该窗口的 `.code-workspace`。Daemon 启动只诊断可能遗留的描述文件，不自动删除；释放数据目录锁或结束旧进程不证明编辑器曾干净退出，也不证明草稿可恢复。

## 跨节点

多节点部署时，Environment 的 Daemon 连接只在一个 owner 节点上。Studio 控制 API 通过 [`IdeOwnerRouter`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/IdeOwnerRouter.java) 按 owner 快照路由：本地 owner 调用 [`IdeViewService`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeViewService.java)，远端 owner 经 [`IdeClusterClient`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/IdeClusterClient.java) 发送具名、类型化的 [`IdeNodeRpc`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/IdeNodeRpc.java) 请求。节点间使用 Platform 的认证 `/ws/cluster` Mux 连接；内部 RPC 与 `ide-http` 流均受节点身份认证和目标 owner 检查保护。浏览器 IDE HTTP 请求转给远端 owner 时，使用有类型请求/响应元数据的 `ide-http` Mux 流，不暴露内部路由。没有 READY owner 或节点认证失败时立即失败，不改投其它节点、不重放命令。

[`IdeNodeRpcHandlers`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/IdeNodeRpcHandlers.java) 在认证的节点 Mux 上处理类型化 IDE 命令与浏览器使用证明 RPC。视图操作使用 `ide.open-view`、`ide.change-directory`、`ide.list-windows`、`ide.focus-terminal`、`ide.open-attachment`、`ide.collapse-mobile` 和 `ide.close-view`；已绑定的浏览器使用证明由事件节点通过 `ide.browser-use.claim-open-intent`、`ide.browser-use.find-exact-intent` 和 `ide.browser-use.active-bound-proofs` 处理。关闭取消以 `IDE_CLOSE_CANCELLED` 原因穿透到调用方。IDE HTTP 由 [`IdeRemoteDataPlaneForwarder`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeRemoteDataPlaneForwarder.java) 以 `ide-http` 流转发，并由 [`ClusterEnvironmentIdeInternalDataPlaneController`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/ClusterEnvironmentIdeInternalDataPlaneController.java) 在 owner 节点接收。

## 从哪里改

- 新增或调整 IDE 动作：同时修改 [`ide.proto`](../../platform/daemon-server/src/main/protocol/ide.proto)、[`ControlProtocolValidator`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolValidator.java)、Daemon 的 [`internal/protocol`](../../daemon/internal/protocol/) 与 [`internal/ide/service.go`](../../daemon/internal/ide/service.go)，并更新 Java/Go golden 与协议测试。协议变化属于 Daemon 发布，见 [Environment Daemon](../operations/environment-daemon.md)。
- 视图服务与快照：[`IdeViewService.java`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeViewService.java)、[`IdeViewSnapshotStore.java`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeViewSnapshotStore.java)；命令适配在 [`daemon`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/daemon/)；数据面与授权在 [`gateway`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/)，跨节点在 [`cluster`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/) 包。
- 浏览器侧栏环境列表、VS Code 窗格与按标签页隔离的恢复状态机位于 [`frontend/src/features/environment/ide`](../../frontend/src/features/environment/ide)。侧栏打开与工作台原生 New Window 共用同一窗格打开流程，每次新建放置都分配独立 `viewId` 并遵循原有选择器、未发送/脏状态与关闭守卫，不自动拆分或移动既有窗格；窗格标题按 `VS Code · <环境名>` 或 `VS Code · <环境名> · <目录末段>` 随绑定目录更新。关闭遵循原生保存 / 不保存 / 取消确认。
- 测试入口：Java [`ControlProtocolCodecTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodecTest.java) 与 Go `daemon/internal/protocol` golden 测试守护 wire 格式；`daemon/internal/ide` 的 Go 测试覆盖视图生命周期；扩展宿主测试位于 [`daemon/ide-extension/extension.test.cjs`](../../daemon/ide-extension/extension.test.cjs)。[`IdeViewSnapshotStoreTest.java`](../../apps/ide/src/test/java/fun/fengwk/kkstudio/ide/view/IdeViewSnapshotStoreTest.java)、[`IdeViewServiceTest.java`](../../apps/ide/src/test/java/fun/fengwk/kkstudio/ide/view/IdeViewServiceTest.java) 与 [`EnvironmentIdeControllerTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/ide/EnvironmentIdeControllerTest.java) 覆盖快照接受、纯读、reason 映射与 Problem 传递。
- 两节点断线换绑、Mux 入站空闲和访问资格变更由 [`IdeConnectionEndedCrossNodeIntegrationTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeConnectionEndedCrossNodeIntegrationTest.java) 验证；使用独立 Studio 事件节点、真实 PostgreSQL 通知及生产 Daemon，需显式配置受管 code-server 发行目录。
- 真实 code-server 链路从 [`IdeProductionChainAcceptanceTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java) 的显式验收命令运行，参数与浏览器入口见[开发与测试](../operations/development-and-testing.md#真实-ide-与-daemon-验收)。该入口需要显式 Node 24、code-server 发行目录与 Playwright 模块；未实际运行的结果或固定用例数不能作为验收结论。

---

上级：[系统设计](../system-design.md)。相关文档：[Harness Environment](harness-environment.md)、[Environment Daemon](daemon.md)、[Web](web.md)、[Platform](platform.md)。
