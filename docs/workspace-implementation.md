# Workspace 与受管 IDE 实施设计

**把编辑器尽快打开，让操作结果可理解，并让每一种状态都有明确的持有者和释放时机。** 本文是本轮重构与体验优化的实施契约；其中新的 PUT、会话续期和资源管理界面属于目标行为，不表示当前发行版已经具备。可立即试用的是文末的本地 VS Code 主题预览。现行协议见 [IDE 模块](modules/ide.md)，已有产品模型见 [Workspace 产品设计](workspace-design.md)。

本轮保持现有 Maven 模块与 Daemon 控制协议 v4。浏览器与内部 API、包结构和本地恢复数据按最终设计统一更新，不保留旧入口、字段别名或双实现。上线只操作明确授权的部署；方案本身不授权重建数据库、覆盖共享配置或替换发行资产。

## 从用户操作定义完成结果

| 操作 | 用户应看到的结果 | 可验证的边界 |
| --- | --- | --- |
| 打开第一个 IDE | 同主题加载画面，随后出现可编辑工作台 | 首屏不白闪；不等待语言服务、索引或恢复终端完成 |
| 再开一个 IDE | 原窗口保持，新窗口独立打开 | 同 Environment 复用 code-server；已有 iframe 不重挂载 |
| 刷新、重连或请求超时 | 恢复原窗口，或明确说明无法确认 | 不偷偷新建替代窗口，不把超时说成创建失败 |
| 长期开着 IDE | 登录和窗口仍有效时可继续请求、重连 | 活跃会话静默续期，不重载工作台或更换绑定代次 |
| 关闭窗口 | 原生保存、放弃、取消；关闭后资源真实退出 | 取消保留；清理失败可见；不删除用户项目文件 |
| Thread 状态变化 | 对应目录行及时变化，其他内容不刷新 | 正常状态通知不额外 GET 整棵 Workspace tree |
| 切换窗格、创建会话 | 树节点、焦点、创建目录一致 | 不抢正在输入的焦点，不挪动已有草稿 |
| 点击 Stop | 显示停止已受理，直到执行状态得到确认 | 不在 HTTP 回执与权威快照之间闪回“可停止” |

“文档 load”“工作台可编辑”“语言服务可用”是三个不同阶段；性能报告和加载文案分别表示它们，不用一个 ready 标志掩盖差异。

## 架构：业务内聚，通信边界可定位

### 包与模块归属

下表中的名称是目标包，不要求为每个子包创建新模块或接口。业务类只为真实的跨边界依赖暴露 public API；同一业务内的校验、快照处理和异常转换保持 package-private。

| 模块与目标包 | 唯一职责 | 主要内容 |
| --- | --- | --- |
| `apps/ide` · `ide.view` | 窗口业务与授权 | 创建、恢复、关闭、绑定版本、用户归属、权威快照缓存、租约协调 |
| `apps/ide` · `ide.http` | 面向浏览器的控制入口 | `/api/ide/**`；参数解码、当前登录主体、调用 owner router |
| `apps/ide` · `ide.browser` | 当前物理事件连接的使用证明 | 本节点登记、revision、打开许可、断线注销；不直接发 HTTP |
| `apps/ide` · `ide.cluster` | 节点间 IDE 控制调用 | owner router、remote client、内部控制入口、事件节点证明 client/controller |
| `apps/ide` · `ide.daemon` | IDE 命令到宿主协议的适配 | 请求句柄、发送与取消、回执解码、已知未发送／结果未知区分 |
| `apps/ide` · `ide.gateway` | 工作台字节数据与浏览器入口 | bootstrap、窗口 Cookie、授权、HTTP 流、WebSocket 隧道及其内部入口 |
| `apps/ide` · `ide.dto` | 公开控制 API 契约 | 前后端生成契约；同形请求不机械复制成内部 DTO |
| `platform/runtime` · `platform.cluster` | 通用节点设施 | 节点注册、有效 owner 路由、TLS、HMAC、有限响应的内部 HTTP 调用 |
| `platform/runtime` · `platform.harness.realtime` | 实时传输 | 订阅租约、PG 通知、短期 payload 缓冲与跨节点回拉 |
| `web` · `web.events` | 浏览器事件连接接入 | `/ws/events`；认证、帧解码、订阅与应用服务调用 |
| `web` · `web.environment` / `cluster` | Environment 管理入口 | 运行快照、受管 Daemon 更新，以及对应内部接口 |
| `web` · `web.daemon` | Daemon 连接接入 | `/ws/daemon` 的准入、升级与 listener |
| [platform/daemon-server](../platform/daemon-server) | Studio 端宿主通信 | Daemon 会话、owner/lease 围栏、控制协议、复用数据隧道 |
| `daemon/internal/ide` | 宿主机 IDE 生命周期 | code-server、view、工作区文件、扩展宿主桥接、关闭和恢复备份 |

浏览器入口依赖显式 `IdeOwnerRouter`；router 本地调用 `IdeViewService`，远端经 `IdeClusterClient` 单跳转发。内部控制入口核对本机 owner 后只调用本地 `IdeViewService`，不再次路由。

窗口业务依赖窄的 `IdeBrowserUseAccess` 使用证明访问契约，负责查询证明和领取本次打开许可。其集群实现本地访问 registry、远端调事件节点；registry 和内部入口不反向依赖该集群实现。数据网关直接使用平台的 [`ClusterInternalAuthentication`](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterInternalAuthentication.java) 与隧道能力。

### 现有实现的迁移落点

| 当前位置 | 迁移结果 |
| --- | --- |
| [IDE 集群装配](../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/ClusterEnvironmentIdeConfiguration.java)中的通用 Bean | 移至平台集群装配；IDE 只装配自己的 router/client |
| IDE 根包的 service、binding、snapshot、lease 类 | 收入 `ide.view`；纯命令适配收入 `ide.daemon`，避免为搬包把全部 helper 改为 public |
| `ide.http` 混放公开与内部 controller | 公开控制入口留在 `http`，内部控制入口进 `cluster`，数据入口进 `gateway` |
| `IdeBrowserUseClient`、路径与内部查询 DTO | 移入 `ide.cluster` 并明确为事件节点客户端；本地 usage record 留在 `browser` |
| `IdeRemoteDataPlaneForwarder` 依赖 `IdeClusterClient` 签名 | 改为直接依赖 `ClusterInternalAuthentication`，数据流不经过 metadata client |
| [平台集群包](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster)中的 realtime 专属类和路径 | 移至 realtime；节点发现、认证和 HTTP 基础能力留在 cluster |
| `web.environment` 的 Daemon admission/listener | 移入 `web.daemon`，Environment 管理 API 不夹杂连接准入 |

模块依赖仍按平台在下、应用在上、Web 组合装配的方向。通用集群启动不能依赖 IDE 被扫描；节点注册先于业务准入，关闭时先停止业务、排空与释放连接，再结束节点生命周期。实时订阅续约和节点心跳仍共用已有调度节奏，不新增定时器框架。

### 节点间传输

短请求统一复用 Platform 的 [`ClusterHttpTransport`](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterHttpTransport.java)：受信目标地址、HTTPS/HMAC、正文大小限制、整次调用 deadline 和取消。IDE 元数据、Environment 运行态与实时 payload 回拉使用该共享 transport；具体的 method/path、DTO、业务错误映射与是否允许对账由各业务 client 持有。IDE 页面与 WebSocket 流式转发仍直接使用平台 HMAC/隧道能力，不交由短请求 transport。普通关闭等待用户保存选择，由调用方明确使用可取消但不设普通短 deadline 的等待策略。

| 交互 | 传输 | 路由依据 |
| --- | --- | --- |
| IDE 打开／恢复／关闭、目录／终端／附件动作 | 内部 HTTPS | 当前 Environment owner |
| 标签页使用证明、打开许可和续租证明 | 内部 HTTPS | 当前 `eventNodeId`，不是任意客户端 URL |
| Environment 运行快照与 Daemon 更新 | 内部 HTTPS | 当前 Environment owner |
| 大实时事件正文回拉 | 内部 HTTPS | 通知中的 origin node ID 经有效节点注册解析 |
| 工作台页面、文件与 WebSocket | 流式 HTTP／专用 WS 隧道 | 当前 owner 与已授权 view |
| 状态广播与执行协调 | PostgreSQL 事务、租约、LISTEN/NOTIFY | 持久事实与已有通知通道 |
| Studio 与 Daemon | 已有 WSS 承载的控制／数据流 | READY 会话及实例身份 |

内部调用不自动重试，不重定向到任意节点；超时不证明远端没有执行。HMAC 认证与 TLS 正文保护保留，内部接口不以浏览器 Cookie 代替集群认证。短请求客户端不承载流式响应或 WS 中继。

## 存储归属与过期记录

PostgreSQL 保持一个数据库、一个 Schema 初始化入口。`schema` 定义结构，各领域持有自己的写入职责；Workspace 与 Harness/Canvas 的跨领域编排沿用同一事务，不把创建内容和建立目录放置关系拆成最终一致的两次写入。

| 存储 | 权威事实 | 生命周期边界 |
| --- | --- | --- |
| PostgreSQL | 账号、配置、空间成员与资源放置关系、执行历史、画布、Work 和连接租约 | 各表按业务归属写入；过期控制记录与用户历史分别处理 |
| S3/MinIO | 对象字节 | 授权、持有关系和清理资格由 PG 决定，不能只凭对象存在授权 |
| Studio 节点内存 | 活跃连接、使用证明、快照缓存、短期 payload | 按连接、实例代次与业务生命周期清理，不能作为永久执行账本 |
| Daemon 内存 | 实际 view、绑定、创建预约、关闭状态 | 随宿主实例有效；窗口是否存在以此为准 |
| Daemon 磁盘 | 配置缓存、凭据、执行恢复材料、工作区描述、草稿备份与扩展数据 | 可再生描述与用户内容分开清理 |
| 浏览器存储 | 布局、偏好、草稿和待确认操作线索 | 按用户/空间/tab 作用域保存，不承担服务端授权 |

目录放置关系不是 Session/Canvas 内容副本；`durable_work` 的领取/租约状态不是 Thread 或 Canvas Run 的业务结果；附件历史引用、Session/Canvas 持有关系、对象字节也不合并成一个模型。资源引用计数对账若需增强，应独立采用只读差异报告和明确修复入口，不把重算引用或自动删对象塞进本轮租约清理。

### PostgreSQL 控制记录的有界清理

租约过期意味着读路径不再选用记录，不等于记录已从表中删除。节点注册与 realtime 订阅各自补齐清理职责：

- 正常停止在业务排空与本节点订阅释放后，按精确 node instance 删除自己的 `cluster_node` 注册行；停止续租后才删除，迟到回调不得重新登记。
- 异常退出残留由现有节点心跳的维护阶段有界清理。先成功续租本节点和本地活跃订阅，再执行一小批清理；每节点最多每 60 秒触发一次，不新增独立调度系统。
- 仅清理 `lease_until` 已早于数据库当前时间一个完整 node lease 的记录；使用 `statement_timestamp()`，不用本机墙钟。`realtime_subscription` 按自己的过期时间处理，不因为一瞬间查不到节点就删除刚续约的订阅。
- 通过按过期时间排序的候选 CTE、`FOR UPDATE SKIP LOCKED` 与最多 128 行的批次删除。删除条件在同一事务中复核，续租先取得行锁并延长有效期的记录必须保留；清理先完成时，恢复节点可用既有 upsert 重新登记，并按续租间隔触发 resync。
- 先处理订阅，再处理过期节点；仍被未过期 `environment_connection` 引用的节点暂不清理。不级联删除 Environment、Thread 或任何业务记录。
- 为清理访问路径在 Schema 增加 `(lease_until, instance_id)` 和 `(lease_until, thread_id, node_instance_id)` 索引；不为清理改动业务主键或引入新的状态表。单次维护事务使用 1 秒 statement timeout，失败只记录计数/错误类别，等下个维护周期，不阻塞主业务或立即重试。

隔离 PG 测试覆盖过期批次上限、多个清理者、续租与删除竞争、停止后迟到回调、节点恢复 upsert/resync，以及活跃业务记录未被删除。已有部署的索引变更需要独立部署步骤和授权，不通过修改 baseline 假装已更新线上数据库。

## 开窗：一次阻塞确认与一次 PUT

### 先明确身份

- `viewId`：用户请求的独立窗口；不是权限凭据。
- `browserSessionId`：标签页恢复身份；复制标签页通过 Web Locks 检测后分配新身份。
- `eventNodeId + connectionId`：当前物理 WebSocket 身份，重连后改变。
- `claimId`：一次不可变的创建或恢复操作；不同参数不能复用。
- `intentRevision`：该操作首次被当前事件连接接受时的 usage revision。后续完整使用名单更新不改变它。
- `daemonInstanceId`：宿主进程代次；不能从 Environment owner 节点 ID 或历史 READY metadata 推断。
- `bindingEpoch`：同一窗口当前绑定的代次；恢复会替换旧代次。

新建时浏览器尚不知道 Daemon 实例，实例由 owner 在发命令前固定；恢复已确认窗口时必须提交最后确认的实例与 binding epoch。窗口、打开许可与重放缓存不新增 PG 表。

### 浏览器协议与打开许可

浏览器先持久化原操作，再发送完整 `ide-use` 名单。每个打开意图增加 `action`（create/resume/recover）及其不可变输入：目录、恢复所需实例/epoch，或待对账原操作身份。服务端限制名单大小，严格校验字段。ACK 返回 usage revision 及各打开意图的 `intentRevision`；浏览器把返回的 intent revision 写回原 pending 后才发 PUT，存储失败不发命令。ACK 不启动 Daemon，也不发入口票据。

owner 执行 PUT 时，除了认证与 owner 检查，还向事件节点调用 `claimOpenIntent`。这是现有 exact-intent 核验的有界扩展，不是独立任务服务。事件节点在连接条目的同一把锁内：

1. 核对登录用户、browser session、view、claim、intent revision 与完整请求内容。
2. 首次调用把本次候选 `daemonInstanceId` 固定在该意图上，返回 `FIRST`；只有这个返回允许发送创建／恢复命令。
3. 同一意图再次调用返回 `REPLAY` 和固定身份，只允许读原结果；请求或实例不匹配返回冲突。
4. 意图撤回、被替换或连接关闭后，后续请求不能取得或重用旧许可。重新加入名单的同 view/claim 会获得新的 intent revision，旧请求不能复活。

许可随当前连接中的有界使用条目存在，后续同形名单或绑定证明更新保留它。owner 在获得 `FIRST` 后复核 READY 身份，再把固定实例填入已有 v4 Daemon 命令。事件节点请求超时或结果不明时不发送命令。许可记录不承担最终窗口状态，也不宣称跨节点重启的持久 exactly-once。核验不是跨节点事务：已经取得 FIRST 的在途命令可能在浏览器断线后完成；该窗口不会因此继续获授权或续租，按窗口租约与安全回收规则收尾。

这个步骤是保证无前置 GET 时不会因 owner 重试而误创建的必要约束：只在某个 Studio 节点的局部变量里固定实例，不能约束下一次落到其他节点的请求。

### API

唯一打开入口：`PUT /api/ide/environments/{environmentId}/views/{viewId}`。公共请求里的用户身份由 Studio 登录取得，不接受调用方自报 userId。

| action | 必需字段（公共连接字段之外） | 允许的副作用 |
| --- | --- | --- |
| `create` | `claimId`、`intentRevision`、可选 `directory` | 只有 `FIRST` 可创建，Daemon 命令使用 epoch 0 |
| `resume` | `claimId`、`intentRevision`、`expectedDaemonInstanceId`、`expectedBindingEpoch` | 只有 `FIRST` 可重绑既有窗口，不改变目录、不新建 |
| `recover` | 新的只读意图身份，以及原 `claimId/eventNodeId/connectionId`、已知的实例和 epoch | 只读快照，恢复原请求结果；不发送 OPEN |

公共连接字段为 `browserSessionId/eventNodeId/connectionId`。路径中的 viewId 与意图必须相同。成功 create/resume/replay 返回当前绑定、目录、工作区路径、一次性 `entryUrl` 与 `entryExpiresAt`；同一绑定可重新签发票据，但不重启窗口或增加 epoch。

请求字段用判别联合生成 TypeScript 契约，不允许 create 偷带 resume 字段。64 位 revision/epoch 保持十进制字符串，时间使用已有毫秒时间戳。创建请求形状如下（占位值须替换为规范 UUID）：

```json
{
  "action": "create",
  "browserSessionId": "<browser-session-uuid>",
  "eventNodeId": "<event-node-uuid>",
  "connectionId": "<connection-uuid>",
  "claimId": "<claim-uuid>",
  "intentRevision": "17",
  "directory": null
}
```

节点间 `POST /internal/ide/browser-use/open-admission` 接收已认证用户、上述冻结字段和候选 Daemon 实例，返回 `FIRST/REPLAY` 与固定实例。该接口用当前目标节点签名、严格 body 解码；无证据/连接已失效与节点不可达分别返回明确冲突/不可用，不返回空成功。已有证明查询与续租查询仍是只读入口。

recover 仅在已有用户绑定或原认证连接证据足以证明归属时返回。当前物理连接仍匹配时可返回入口；需要换连接时只返回已确认绑定和 `requiresResume=true`，浏览器登记一条新的 resume 意图后显式恢复。归属不可证明则拒绝；查不到 view 且不能证明原命令未执行则返回 `IDE_OUTCOME_UNKNOWN`，不创建替代窗口。

重复 PUT、节点转发重入和丢回执只能命中既有许可的 REPLAY。Daemon 的 256 条重放缓存仅是快速回放机制，不是永久幂等账本；被淘汰时依据现存 view 的原 claim/绑定纯读确认。窗口已关闭、实例已变或状态未知均不重新 create。

### 正常路径与异常路径

```text
浏览器 ── ide-use / ACK ──→ A：事件节点
浏览器 ── PUT ───────────→ B：HTTP 入口
                           └─ 内部 HTTPS → C：Daemon owner
                                              ├─ claimOpenIntent → A
                                              └─ OPEN_VIEW → Daemon
浏览器 ← 当前绑定 + 一次性入口 ← B ← C
浏览器 ── iframe bootstrap → 工作台
浏览器 ── 后台更新 bound usage → A
```

“一次确认”是指首屏关键路径只等待一次 usage ACK。打开成功后仍需后台登记包含 binding epoch 的持有证明，以便后续续租；该 ACK 不阻塞 iframe 加载。

| 场景 | 处理 |
| --- | --- |
| owner 与事件节点相同 | 同进程查验许可，不发内部 HTTP |
| PUT 回执丢失、同一 WS 仍有效 | 原身份重发 PUT；REPLAY 仅对账、重新发入口，不重复 OPEN |
| 事件节点／WS 换代 | 旧请求不可执行；恢复 pending 后先 recover，不把旧操作重新登记为新 create |
| 获得许可后、命令发出前 owner 崩溃 | 对账可能仍是 unknown；不为可用性牺牲不重复副作用 |
| Daemon 实例改变 | 已确认窗口返回 gone；待确认操作保持未知或明确旧实例失效，不自动替换 |
| 所有权证据丢失 | fail closed；说明无法认领，可由用户明确打开新窗口 |

前置 GET 从新建热路径删除。独立只读快照仍可用于目录操作等确有需要的功能；浏览器不为每次开窗先请求一次快照。旧 POST 打开入口、旧 DTO 字段和旧前端调用全部替换。相关 WS codec、生成契约、mock 与矩阵同时更新。

## 快速进入工作台

### 轻量启动和真实计时

code-server 主服务按 Environment 复用；每个 view 的工作区描述和扩展宿主独立，终端按需创建。打开新窗不启动 Agent LSP，不等待已有终端恢复或语言索引。用户可在当前工作区启用语言扩展，IDE 不另造语言服务器安装和管理系统。

受管发行的轻量基线显式验证内建语言扩展、用户扩展和恢复文件的激活行为。文件浏览、编辑、ripgrep 搜索和 bridge 保持可用；已明确启用的语言扩展不被启动代码反复禁用。工作区启用语义必须在固定 code-server 发行版验证，不能用本机 VS Code 的菜单推断已验收。

| 时间点 | 事实 | 收集位置 |
| --- | --- | --- |
| T0 | 用户确认目标窗格 | Workspace renderer |
| T1 | 打开意图 ACK | app-events manager |
| T2 | PUT 返回已确认绑定 | IDE control client |
| T3 | iframe 文档 load | iframe handler |
| T4 | 工作台布局完成、编辑器可交互 | 受管 workbench 的窗口级 ready 消息 |

T4 在受管工作台原生首次布局和编辑器组就绪后，以同源 `postMessage` 发送 `kk-studio.ide.workbench-ready`，携带 `viewId` 和十进制字符串 `bindingEpoch`；宿主严格检查 source、origin、当前绑定。T4 不等 extension-host bridge ready 或所有扩展激活。错误页不发送 T4；加载错误显示重试/重新进入，不无限转圈。日志只记录关联 ID、阶段和 duration，不记录票据、Cookie、文件正文或完整宿主路径。

在同一机器、同一目录与同一网络条件下比较冷启动、第二个新窗、原窗口恢复。报告 T1−T0、T2−T1、T3−T2、T4−T3 和总耗时，同时核对 code-server PID。达成“零前置 GET、一次阻塞 ACK、第二窗不重启主服务”后，再依据实际 p50/p95 决定是否优化静态资源；不在没有基线时承诺固定秒数。

### 加载前白闪与加载后主题分开处理

iframe 创建起保持隐藏、照常加载；容器、iframe 背景和遮罩使用同一语义底色，铺满容器避免底部缝隙。T4 到达后才展示工作台并撤掉遮罩，不使用固定延时，也不让初始 about:blank 的 load 提前撤罩。工作台首帧使用与最终主题一致的启动色。

窗口切换、全屏和重排保持 iframe DOM 身份稳定，只调整可见性和布局。窗口关闭失败时不卸载 iframe。

### 搜索与静态资源

Ctrl+P 文件候选搜索继续使用 VS Code 自带的 ripgrep，不依赖 LSP，也不接 Agent 搜索。归档保留 `@vscode/ripgrep-universal` 与对应平台 `rg/rg.exe`。归档内 Node 的模块导入、二进制执行和真实工作台 Ctrl+P 搜索分别验收；`rg --version` 成功不等于完整 UI 搜索已通过。

若实测证明按 view 的资源 URL 导致重复下载占主导，再为发行包中的不可变 JS/CSS/字体设计版本化共享缓存。缓存键包含 runtime 版本或内容摘要；用户文件、扩展私有数据、工作区配置和带身份响应不进入共享缓存。该优化不作为首轮开窗重构的前提。

## 长会话与资源回收

### Cookie 续期与窗口租约

入口票据保持一次性、30 秒有效，绑定当前用户、Environment、Daemon 实例、view、epoch 与 workspace。浏览器持有的窗口 Cookie 保持 HttpOnly、SameSite=Strict、view Path 和可信 HTTPS 下 Secure。Studio 登录、窗口 Cookie、Daemon view lease 是独立有效期。

`GET /ide/{environmentId}/{viewId}/__ide/session` 在有效时返回 200 和 `{serverTime, expiresAt}`，不续期。`POST` 在同一 endpoint 续期当前未失效会话，返回同形 200；其他方法返回 405，两者均 `Cache-Control: no-store`。POST 先做精确同源与 Studio 登录检查，再核验 Cookie、OPEN 快照、当前实例/epoch/workspace 和活跃 bound proof；服务端登记与 Set-Cookie 使用同一截止时刻。续期不重新 bootstrap、不执行 OPEN、不改变 epoch、不重载 iframe。

前端按 `expiresAt - serverTime` 而非本机墙钟，为每个持有窗口安排截止前 5 分钟的一次续期，页面恢复时重算；不每秒探测。401 停止续期并提示重新认证/进入，409 转入绑定恢复，503 保留状态并等待已有连接恢复事件。超时不循环重试。到期 Cookie 不因 POST 自动复活；重新进入仍经已认证的绑定流程。续期不能延长已撤销的 Studio 登录。

### 清理按资源类别执行

| 资源 | 正常关闭 | 异常退出／启动 |
| --- | --- | --- |
| 当前 view 与流、扩展宿主、终端 | 等实际退出证明后删除记录 | 旧实例不可复用；先终止受管进程范围 |
| `ide/views/<viewId>.code-workspace` | cleanup.complete 后删除 | 独占数据目录锁且旧进程已退出后，清理明确归属的孤儿描述文件 |
| `ide/recovery/` 完整草稿备份 | 保留供取回与离线归档 | 保留；不进入孤儿文件清扫 |
| 安装扩展、用户设置、共享扩展数据 | 保留 | 保留 |
| 窗口专属 workspace storage | 先核实版本对应关系和原生清理 API | 没有确定映射时不猜测哈希路径或删除整个 user-data |
| 私有 IPC 目录 | 随服务退出清理 | 有真实归属与失活证据才清理 |
| 用户工作目录和项目文件 | 不改动 | 不改动 |

孤儿扫描仅处理私有 `views` 目录中规范 viewId 命名的普通描述文件；不跟随符号链接，不递归扫用户目录，不仅凭 mtime 判定失活。清理失败报告位置类别和原因，不回显文件内容。

显式关闭继续调用 VS Code 保存/放弃/取消；取消保留窗口。控制不可达或结果未知时，用户可明确确认强制关闭，界面说明未保存内容风险。强制关闭仍等待真实资源退出证明，不能把超时记为 CLOSED。

标签页关闭只撤回证明，不等同于主动销毁。最后有效证明后约 10 分钟到期，仅在证明干净或完整可恢复备份已持久化时自动回收。无法观察的编辑器、untitled 文档、备份失败或额度不足都延后；Windows 的不可安全导出场景继续保留现场。最后窗口、预约和数据流均退出后，空闲 1 分钟停止主服务。

在现有 Environment 管理/IDE 界面提供有权限访问的窗口列表，至少显示窗口、目录末段、状态、未释放原因和重试/恢复/关闭动作。完整路径只在授权详情中显示，不把其他用户的 view 元数据混入列表；管理员身份不自动赋予他人窗口所有权。列表使用只读 owner 查询，不触发进程启动，也不高频轮询。

窗口管理界面与事件节点缓存分别在 view 关闭、实例换代、Environment 删除时淘汰。进程内缓存没有活动连接时的残留清理复用节点/环境生命周期，不增加独立清扫调度系统。

## 实时事件：只更新发生变化的行

每个标签页保持一条 `/ws/events`，按资源复用订阅。Workspace 目录树与 Thread 执行树是不同查询，不能因为一个 Thread 更新而让所有已打开 pane 重读。

- 普通 Thread 状态变化投递公开执行根的完整单行摘要；私有子执行映射到公开根，不泄露内部根。
- 目录版本相同且目标行存在时可跨多个 Thread 版本应用摘要；不要求 +1 连续版本。
- 旧版本丢弃，完全相同摘要去重；同版本但子执行状态改变的合法摘要仍更新。
- HTTP 在途读取结束时合并期间更新过的行，迟到基线不覆盖新事件。
- 目录拓扑变化、缺基线/目标行、较新目录版本、resync 或断线恢复才重新读取完整树。
- 数据库投影从 LISTEN 回调移到已有有界串行发布路径；无订阅不做重投影，过载或失败转 resync，不静默丢最终状态。
- 按[共享 Workspace 成员方案](workspace-membership.md#实时撤权与客户端状态)同步「我的空间」：分配或移除只刷新当事人的列表，空间元数据变化刷新现成员的列表。发送端在交付受保护帧前按主库当前权限最终准入；通知仅用于加速失效。客户端丢弃失权正文、缓存与订阅，个人草稿及未知请求不转交或自动重发。

验收以普通 Thread 状态变化的额外 Workspace tree GET 为零为准。结构操作继续全量恢复，不把行级增量宣传为全树拓扑增量。

Workspace 成员资格只授权 Studio 产品资源，不转移 IDE 窗口所有权或个人浏览器视图。IDE 视图仍绑定登录用户、browser session 与当前连接；附件进入 IDE 同时要求当前成员资格和本人视图授权。`workspacePath`、`.code-workspace` 与宿主文件属于 Environment/OS 边界，不等同产品 Workspace；共享 Environment 上的终端、工具与 VS Code 仍受 Daemon 的 OS 账号权限控制。

## 工作区与对话交互

### 焦点、目录和草稿

已打开 Thread 的可编辑 Composer 接受显式焦点意图；首发成功换成真实 Thread 时交接同一意图。用户在等待期间已点向别处、打开菜单或弹窗时，迟到结果不能把焦点抢回。单窗格重开同一 Thread 保留 binding 和草稿，只聚焦；不同 Thread、多窗格与非空草稿仍走原有确认。

窗格被选中后，树选择对应 Thread/Canvas 并展开祖先、滚动到可见位置，但选择同步本身不抢输入焦点。手动折叠不被每次状态事件重置。鼠标 pointer-enter 可切换焦点上下文，活跃输入、IME、弹窗、拖拽、触控期间保持原焦点；不在 mousemove 中反复 focus。IDE 不属于目录资源，不伪造树节点。

新空草稿从当前目录上下文向上查找最近 Folder；Folder 本身可作为目标，找不到才用首个根目录。明确“在此目录新建”的操作优先；用户开始输入或添加附件后固定目录，不因 hover 改变。目标目录删除时在发送前明确提示重新选择，不悄悄换到根目录。

新目录只有保存/Enter 才提交。Escape、取消、尚未提交时点外部不发 POST、不抢焦点；pending 不允许误取消，结果未知保留原 payload 和幂等键。新空间默认目录为 `Default`/`默认`，已有目录不重命名。

### 状态栏、命令和停止

Thread 底部状态栏默认展开，使用可访问的折叠按钮；折叠只影响只读状态文本，不隐藏停止、错误或人工审批。状态保存在当前 pane 生命周期内，不新增服务端设置。左侧 Status 分组折叠是另一项组件行为，不能替代 Footer 折叠。

| 命令/控件 | 行为 |
| --- | --- |
| `/tree` | 打开侧栏/窄屏抽屉，退出阻挡目录的全屏，切 Directory 并聚焦当前选中行；只移动焦点，不清其他草稿或触发网络写入 |
| `/compact` | 调现有压缩接口并携带当前 expectedVersion；仅可用的执行根启用，pending 防重入；不发送一条普通消息假装执行命令 |
| Stop | 区分请求在途、已受理等待快照、已停止/仍有退出待确认；接受回执后不闪回可再次停止，不能把受理等同于外部进程已退出 |
| 工具调用时间 | hover 和键盘 focus 显示真实时间戳，本地化格式；缺数据不显示，不把 updatedAt 当执行耗时 |

Stop 保留原 stopRequestId 的未知结果恢复、用户/Thread 隔离和旧 binding 回执守卫；权威快照或明确失败收束显示状态。主 Thread 与压缩分支使用相同语义，复用确有相同逻辑的 hook，不复制一套临时布尔标志。新增错误态包含版本冲突和压缩不可用原因，不把 409 静默丢给未渲染的 conflict 状态。

Debug 标题和关闭按钮同一行对齐；中列选中后右列直接展示详情，移除重复角色标题与关闭按钮。历史请求预览顶部提供“返回详情”，窄屏支持 Escape 返回。上下文显示统一为 `ctx 11K/272K`。

### 选择、图片和其余一致性

问卷保持 radio/checkbox 的语义、aria-checked 和键盘操作，统一指示器尺寸；选中用柔和底色和主题色，不使用突兀外框。焦点轮廓仍清楚可见。Canvas 使用画板类图标，Workspace 左侧使用 K logo。同一资源列表多列等高，窄屏自然高度；Plugin 多操作换行，长文字不溢出。快捷键列表保留内容，删除无用“只读”说明。

普通图片默认档位来自系统设置 `storageMedia.imageTier`，初始化默认改为 `1080P`，不在 Composer 写死。保留单图 `720P/1080P/ORIGINAL`，不放大小图。已有部署通过明确的设置操作调整，不覆盖管理员自定义值或已有草稿选择；`read` 工具的 1080P 行为保留。

有效图片预算仍取系统配置（默认 20）与模型已知上限的较小值。服务端按既有契约在接受消息前处理超限并保留说明；前端对已知数量尽早提示，同时显示最终接受/省略结果，不另造一套不同的限制。图片真实字节校验、旋转与动画画布识别不回退。

初始管理员用户名支持 `KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME`，未配置时为 `kkstudio`；只在空库创建，不重命名已有管理员。首次登录预填可编辑用户名，锁屏显示实际账号；退出确认使用 danger 样式。NAS Compose 透传用户名与密码变量，密码不写死，不因用户名相同而放宽密码规则。

## 工作台主题：先本地验证，再接入受管 IDE

主题与 iframe 白闪是两项交付：主题统一加载后的视觉语言，遮罩保护加载前画面。当前视觉范围是一套深色主题；不新增无需求的浅色主题切换系统。

### 配色与范围

[前端语义 token](../frontend/src/styles.css)是唯一工作台色源。[主题映射](../scripts/dev/preview/vscode-theme/src/kk-studio-dark.tokens.json)把语义色编译成 VS Code 原生 color IDs，产物中没有 CSS var，也没有运行时 DOM 注入。

| 语义 | 当前颜色 | VS Code 区域 |
| --- | --- | --- |
| `--stage-bg` | `#0d0f0e` | 编辑器、欢迎页、终端、内容面板 |
| `--bg` / `--surface-overlay` | `#101412` | 状态栏 / Explorer、活动栏 |
| `--surface` | `#171c19` | 标题栏、标签栏 |
| `--surface-hover` | `#1b211e` | 悬浮层次 |
| `--surface-raised` | `#202723` | 输入框和需要抬高的控件表面 |
| `--border` | `#2b342f` | 卡片边框、分区的 1px 分隔与项目焦点样式 |
| `--border-hover` | `#3e4b43` | 分栏拖动手柄 |
| `--fg` / `--fg-muted` | `#edf2ed` / `#9aa59d` | 正文与次要信息 |
| `--accent` / `--fg-on-accent` | `#71e79a` / `#102015` | 主按钮、链接和可交互强调 |
| `--accent-soft` | 强调色 13% 透明度 | 文件列表、菜单、标签的柔和选中态 |

边框只表达真实分组或状态；避免外层 pane 和内层工作台重复包围。滚动条滑块从 `--fg-muted` 派生，贴近 KK Studio 原生滚动条的明度，同时保留透明度以显示滑块下方的错误和搜索标记。编辑器概览标尺不再使用额外分隔线。错误、警告、信息保留各自颜色。原生 Dark Modern 的 tokenColors 和 semanticTokenColors 不改，主题不调整终端 ANSI、字体、图标、布局或控件尺寸。

主题通过原生 colors/theme 机制生效。受管接入的验收要求是启动背景跟随最终主题、保留用户选择、且不修改项目中的 `.vscode/settings.json`；窗口偏好不能写入共享的用户设置。

### 预览与生产接入

本地预览扩展为 `kk-studio.kk-studio-theme-preview`，主题名 `KK Studio Dark`。它只贡献主题，没有 JS 入口、activationEvents、命令、运行依赖或网络请求；语法基线从本机 VS Code 1.148.0 的内建主题固定提取，保留 MIT 来源与校验值。预览限制在匹配版本范围，不能据此声称受管 code-server 已视觉验收。

离线构建输出 VSIX、完整主题 JSON，以及仅工作台颜色的 `workbench.colorCustomizations` JSON。隔离预览可使用独立设置体验 10px 编辑器滚动条和紧凑布局；这两项不写进 VSIX，也不改变 Explorer 和终端的滚动条宽度。详细命令、预览和撤销见 [主题预览使用说明](../scripts/dev/preview/vscode-theme/README.md)。使用覆盖 JSON 时须合并而不是替换整个 settings；高对比主题应保留原生策略，不把普通深色覆盖全局套到它上面。

[受管主题构建与浏览器探针](../scripts/dev/preview/vscode-theme/README.md#受管构建与浏览器验证)基于校验过的 `4.146.0-kk.1` Linux AMD64 归档，以 `1.146.0` 的实际注册键及内建语法生成并验证主题贡献。派生包只用于临时验证。显式工作区主题可跨窗口独立生效；默认用户级偏好仍共享。派生包将受管默认主题、启动色和 HTML 初始背景接到同源颜色；原生工作台建立后，显式选择的其他主题不受启动背景覆盖。正式接入须发布新的 runtime 版本及 SHA256，再更新 Daemon manifest，不覆盖已有资产。

本地视觉核对按截图中“左侧目录—中间 IDE—右侧聊天”的层次执行：底色衔接、标题/标签/状态栏、蓝色主按钮替换、分割线、Ctrl+P、菜单、输入焦点、普通源码、终端与错误/警告状态。至少观察全屏与窄窗；色值/对比度检查不能代替这一步。

## 实施切片与验收

各切片更新对应源码、测试、生成契约和现行文档，删除被替代实现。现有本地修复按真实 diff 集成，不重复开发；提交与验证状态记录在工作区 NOTES，不写进稳定协议描述。

| 切片 | 范围与依赖 | 必须交付的证据 |
| --- | --- | --- |
| 主题预览 | 不依赖业务重构 | 可复现 VSIX、语义映射、语法未变、无执行代码、基础对比度；用户原生 VS Code 目检 |
| 包与装配 | 平台 cluster、IDE 边界、Web Daemon 接入 | 无循环依赖；无 IDE 时通用集群可装配；内部入口不再次路由 |
| 打开契约 | 依赖清晰 owner/事件节点边界 | 一次阻塞 ACK＋一次 PUT；同形重复不重复 OPEN；节点换代、未知结果、缓存淘汰不误创建 |
| 会话和释放 | Cookie、view、缓存与本地文件 | 续期不重载/重绑；关闭取消、跨用户拒绝、备份失败、孤儿清理；用户文件不动 |
| 控制记录清理 | 平台节点注册与 realtime 订阅，依赖装配归位 | 过期行批量回收；续租竞争不误删；业务历史、附件与对象不受影响 |
| 启动性能与搜索 | 使用固定 runtime | 冷/热/恢复分段计时；code-server PID 复用；原生三平台搜索与插件激活事实 |
| 实时事件 | 集成行摘要与发布器修正 | 普通状态零额外 tree GET；迟到基线不回滚；断线/拓扑恢复；只有当前成员收到空间内容 |
| 导航与 Thread | 集成已有焦点/Debug修复 | 最近目录、草稿锁定、鼠标/键盘/窄屏焦点；/tree、/compact、Stop 和 Footer |
| 视觉与配置 | 主题目检后接入；图片、账号、NAS | 首帧不白闪；主题不串窗；1080P 默认来源唯一；既有管理员与显式设置不覆盖 |

多节点用固定三节点拓扑验证：WS 在 A、HTTP 入口在 B、Daemon 在 C。覆盖 FIRST 后 C 中断、ACK 后 A 中断、PUT 回执丢失、旧连接迟到、同 claim 参数漂移、恢复时旧 epoch、view 已关闭和 Daemon 换代。所有失败不得借新的 claim/view 隐式绕过原操作。

定向单测负责映射与状态推进；真实 HTTP/WS 集成测试负责认证、owner 路由、Cookie、流取消和表单字节转发；浏览器测试负责 iframe、焦点、草稿与交互。新增核心逻辑按模块 JaCoCo 门禁验证，目标行覆盖率至少 90%；不降低原有门禁。

本地只执行与切片直接相关的静态检查、编译和定向测试；授权推送后确认完整 CI 已触发。Daemon 候选版本与项目版本一致，控制协议仍为 v4；Linux/macOS/Windows 原生归档 smoke、完整工作台搜索、Release 归档和 SHA256 完成后才宣布发布完成。真实 Hub、付费生成、线上 S3、共享数据库和已有部署不用于本轮默认验证。
