# Workspace 与受管 IDE 实现

Workspace 负责组织用户的空间和执行历史；受管 IDE 把已授权用户连到 Environment 上的编辑器，窗口的打开、绑定和安全回收由 Daemon 驱动。下文描述当前代码的装配与交互。接口字段见 [IDE 模块](modules/ide.md)，空间、目录和会话的关系见 [Workspace 产品设计](workspace-design.md)。共享 Workspace 使用当前 V1 从空库初始化，不迁移旧接口、浏览器状态或业务历史；部署范围见[空库切换](workspace-membership.md#空库切换与停止条件)。

## 用户操作与状态

| 操作 | 用户看到的结果 | 状态边界 |
| --- | --- | --- |
| 打开第一个 IDE | 显示加载遮罩，随后出现可编辑工作台 | 工作台就绪后撤罩；不等待语言服务、索引或恢复终端完成 |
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

| 模块与包 | 职责 | 主要内容 |
| --- | --- | --- |
| `apps/ide` · `ide.view` | 窗口业务与授权 | 创建、恢复、关闭、绑定版本、用户归属、权威快照缓存、租约协调 |
| `apps/ide` · `ide.http` | 浏览器控制入口和事件节点内部入口 | `/api/ide/**`；登录主体、owner 路由；`/internal/ide/browser-use` 查询和领取许可 |
| `apps/ide` · `ide.browser` | 当前物理事件连接的使用证明 | 本节点登记、revision、打开许可、断线注销与事件节点客户端 |
| `apps/ide` · `ide.cluster` | 节点间 IDE 控制调用 | owner router、remote client、owner 内部控制入口 |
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

窗口业务通过 [`IdeBrowserUseAccess`](../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/IdeBrowserUseAccess.java) 查询证明和领取打开许可：本地直接访问 registry，远端调用事件节点。数据网关直接使用平台的 [`ClusterInternalAuthentication`](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterInternalAuthentication.java) 与隧道能力。

[Platform 集群配置](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterConfiguration.java)提供通用设施；[IDE 集群配置](../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/ClusterEnvironmentIdeConfiguration.java)装配 owner router 和控制客户端。Web 组合应用并接入浏览器、Daemon WebSocket。节点注册先于业务准入，关闭时先停止业务、排空与释放连接，再结束节点生命周期。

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

PostgreSQL 使用一个数据库和唯一的 Flyway V1 初始化入口。`schema` 定义结构，各领域持有自己的写入职责；Workspace 与 Harness/Canvas 在同一事务里创建内容并建立目录放置关系。配置导出不包含业务历史；独立空库、原库及 S3 备份的保护边界见[部署指南](operations/deployment.md#空库重建与恢复)。

| 存储 | 权威事实 | 生命周期边界 |
| --- | --- | --- |
| PostgreSQL | 账号、配置、空间成员与资源放置关系、执行历史、画布、Work 和连接租约 | 各表按业务归属写入；过期控制记录与用户历史分别处理 |
| S3/MinIO | 对象字节 | 授权、持有关系和清理资格由 PG 决定，不能只凭对象存在授权 |
| Studio 节点内存 | 活跃连接、使用证明、快照缓存、短期 payload | 按连接、实例代次与业务生命周期清理，不能作为永久执行账本 |
| Daemon 内存 | 实际 view、绑定、创建预约、关闭状态 | 随宿主实例有效；窗口是否存在以此为准 |
| Daemon 磁盘 | 配置缓存、凭据、执行恢复材料、工作区描述、草稿备份与扩展数据 | 可再生描述与用户内容分开清理 |
| 浏览器存储 | 布局、偏好、草稿和待确认操作线索 | 按用户/空间/tab 作用域保存，不承担服务端授权 |

目录放置关系不是 Session/Canvas 内容副本；`durable_work` 的领取/租约状态不是 Thread 或 Canvas Run 的业务结果；附件历史引用、Session/Canvas 持有关系与对象字节各有自己的生命周期。控制记录到期不会重算引用、删除对象或清除业务历史。

### PostgreSQL 控制记录的有界清理

租约过期意味着读路径不再选用记录，不等于记录已从表中删除。节点注册与 realtime 订阅按以下边界清理：

- 正常停止在业务排空与本节点订阅释放后，按精确 node instance 删除自己的 `cluster_node` 注册行；停止续租后才删除，迟到回调不得重新登记。
- 异常退出残留由现有节点心跳的维护阶段有界清理。先成功续租本节点和本地活跃订阅，再执行一小批清理；每节点最多每 60 秒触发一次，不新增独立调度系统。
- 使用 `statement_timestamp()` 判断到期，不用本机墙钟。节点和订阅都在自己的 `lease_until` 后再保留一个对应租约周期；节点短时不可见不会导致刚续约的订阅被删除。
- 通过按过期时间排序的候选 CTE、`FOR UPDATE SKIP LOCKED` 与最多 128 行的批次删除。删除条件在同一事务中复核，续租先取得行锁并延长有效期的记录必须保留；清理先完成时，恢复节点可用既有 upsert 重新登记，并按续租间隔触发 resync。
- 先处理订阅，再处理过期节点；仍被未过期 `environment_connection` 引用的节点暂不清理。不级联删除 Environment、Thread 或任何业务记录。
- V1 使用 `(lease_until, instance_id)` 和 `(lease_until, thread_id, node_instance_id)` 索引支持清理访问路径。单次维护事务使用 1 秒 statement timeout，失败只记录计数/错误类别，等下个维护周期，不阻塞主业务或立即重试。

并发清理的回归入口是 [`ClusterLeaseReapPostgresIntegrationTest`](../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/cluster/ClusterLeaseReapPostgresIntegrationTest.java)。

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

浏览器先持久化原操作，再发送完整 `ide-use` 名单。每个打开意图增加 `action`（create/resume/recover）及其不可变输入：目录、恢复所需实例/epoch，或待对账原操作身份。recover 的原操作身份由原 claim、事件节点和物理连接组成；可选 expected instance 可单独提供并与查询结果实例精确比较，expected epoch 若提供必须与 instance 成对，并与原 claim 的精确结果 epoch 比较。服务端限制名单大小，严格校验字段。ACK 返回 usage revision 及各打开意图的 `intentRevision`；浏览器把返回的 intent revision 写回原 pending 后才发 PUT，存储失败不发命令。ACK 不启动 Daemon，也不发入口票据。

owner 执行 PUT 时，除认证与 owner 检查外，还通过 `claimOpenIntent` 向事件节点领取打开许可。事件节点在连接条目的同一把锁内：

1. 核对登录用户、browser session、view、claim、intent revision 与完整请求内容。
2. 首次调用把本次候选 `daemonInstanceId` 固定在该意图上，返回 `FIRST`；只有这个返回允许发送创建／恢复命令。
3. 同一意图再次调用返回 `REPLAY` 和固定身份，只允许读原结果；请求或实例不匹配返回冲突。
4. 意图撤回、被替换或连接关闭后，后续请求不能取得或重用旧许可。重新加入名单的同 view/claim 会获得新的 intent revision，旧请求不能复活。

许可随当前连接中的待绑定条目存在；更新其他名单项时保留未变的意图，改为已绑定证明时删除该待绑定许可。owner 在获得 `FIRST` 后复核 READY 身份，再把固定实例填入已有 v4 Daemon 命令。事件节点请求超时或结果不明时不发送命令。许可记录不承担最终窗口状态，也不宣称跨节点重启的持久 exactly-once。核验不是跨节点事务：已经取得 FIRST 的在途命令可能在浏览器断线后完成；该窗口不会因此继续获授权或续租，按窗口租约与安全回收规则收尾。

实例由事件节点固定，不依赖持有 HTTP 请求的 Studio 节点，因此换 HTTP 入口也不能绕过同一意图的许可。浏览器使用唯一的 `PUT /api/ide/environments/{environmentId}/views/{viewId}` 打开、重绑或对账，请求字段与响应见 [IDE 开窗与使用证明](modules/ide.md#开窗与使用证明)。

节点间 `POST /internal/ide/browser-use/open-admission` 接收已认证用户、上述冻结字段和候选 Daemon 实例，返回 `FIRST/REPLAY` 与固定实例。该接口用当前目标节点签名、严格 body 解码；无证据/连接已失效与节点不可达分别返回明确冲突/不可用，不返回空成功。已有证明查询与续租查询仍是只读入口。

recover 仅在已有用户绑定或原认证连接证据足以证明归属时返回，并按原 claim、原 event node 与原 connection 只读核对绑定。它不发送 `OPEN_VIEW`。若原 resume 已提交但 HTTP 回执丢失，浏览器发送 recover 时只带已知实例，不把输入旧 epoch 当作结果围栏。当前物理连接仍匹配时可返回入口；需要换连接时只返回已确认绑定和 `requiresResume=true`，浏览器登记一条新的 resume 意图，使用结果中的权威实例与 epoch 显式恢复。归属不可证明则拒绝；查不到 view 且不能证明原命令未执行则返回 `IDE_OUTCOME_UNKNOWN`，不创建替代窗口。

在待绑定意图仍有效时，重复 PUT 命中既有许可的 `REPLAY`，只读 Daemon 快照中的原 claim 和绑定，不重发 `OPEN_VIEW`。Daemon 的命令重放缓存不是持久账本；窗口已关闭、实例已变或状态未知均不重新 create。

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
| PUT 回执丢失、同一 WS 仍有效 | 复用原 claim、冻结意图和该连接上已登记的打开许可重发完全相同 PUT；REPLAY 只读对账、按需重新发入口，不重复 OPEN。旧 resume 输入 epoch N 对应已提交结果 M>N 时仍按 M 对账 |
| 事件节点／WS 换代 | 登记新的 recover 意图，按原 claim、事件节点和连接只读核验；确认结果后以其权威实例与 epoch 显式 resume，不把旧操作重新登记为新 create |
| 获得许可后、命令发出前 owner 崩溃 | 对账可能仍是 unknown；不为可用性牺牲不重复副作用 |
| Daemon 实例改变 | 已确认窗口返回 gone；待确认操作保持未知或明确旧实例失效，不自动替换 |
| 所有权证据丢失 | fail closed；说明无法认领，可由用户明确打开新窗口 |

窗口清单是用户主动查看当前账号资源的独立只读请求，不在开窗热路径上。

## 快速进入工作台

### 轻量启动和真实计时

Daemon 启动时不启动 code-server。首个 view 按需启动，同一 Environment 的并发开窗共享启动尝试，后续窗口复用运行中的主服务。每个 view 有独立的工作区描述和扩展宿主，终端按需创建。打开新窗不启动 Agent LSP，不等待已有终端恢复、语言索引或扩展激活；语言扩展由工作台管理。

| 时间点 | 事实 | 收集位置 |
| --- | --- | --- |
| T0 | IDE 窗格进入打开或恢复流程 | 浏览器对账状态机 |
| T1 | 打开意图 ACK | app-events manager |
| T2 | PUT 返回已确认绑定 | IDE control client |
| T3 | iframe 文档 load | iframe handler |
| T4 | 工作台布局完成、编辑器组就绪 | 受管 workbench 的窗口级 ready 消息 |

T4 在受管工作台原生首次布局和编辑器组就绪后，以同源 `postMessage` 发送 `kk-studio.ide.workbench-ready`，携带 `viewId` 和十进制字符串 `bindingEpoch`；宿主严格检查 source、origin、当前绑定。T4 不等 extension-host bridge ready 或所有扩展激活。错误页不发送 T4；加载错误显示重试/重新进入，不无限转圈。日志只记录关联 ID、阶段和 duration，不记录票据、Cookie、文件正文或完整宿主路径。

比较冷启动、第二个新窗和原窗口恢复时，保持机器、目录与网络条件一致；按 T1−T0、T2−T1、T3−T2、T4−T3 分开读耗时，并用 code-server PID 区分启动与复用。若工作台先于 iframe `load` 就绪，立即展示工作台，等两项事件都到达后再记录完整阶段；此时 T4−T3 为负数，不拿 T2 补作 T3。

### 加载前白闪与加载后主题分开处理

iframe 创建起保持隐藏、照常加载；容器、iframe 背景和遮罩使用同一语义底色，铺满容器避免底部缝隙。T4 到达后才展示工作台并撤掉遮罩，不使用固定延时，也不让初始 about:blank 的 load 提前撤罩。受管默认主题的启动色与工作台底色一致；显式主题在原生设置加载后生效。

窗口切换、全屏和重排保持 iframe DOM 身份稳定，只调整可见性和布局。窗口关闭失败时不卸载 iframe。

Ctrl+P 文件候选搜索使用 VS Code 自带的 ripgrep，不依赖 LSP 或 Agent 搜索。归档保留 `@vscode/ripgrep-universal` 与对应平台 `rg` 或 `rg.exe`；归档烟测验证打包的模块和二进制可用，不替代真实工作台搜索。

## 长会话与资源回收

### Cookie 续期与窗口租约

Studio 登录、窗口 Cookie 和 Daemon view 租约各自到期。一次性票据用于进入窗口；窗口 Cookie 续期需要原会话仍有效、存在当前绑定证明，且不更改绑定或重载工作台。Daemon view 租约由独立的心跳轮次与持有证明延长。详见 [IDE 浏览器会话与数据面](modules/ide.md#浏览器会话与数据面)。

### 清理按资源类别执行

| 资源 | 正常关闭 | 异常退出／启动 |
| --- | --- | --- |
| 当前 view 与流、扩展宿主、终端 | 等实际退出证明后删除记录 | 旧实例不可复用；先终止受管进程范围 |
| `ide/views/<viewId>.code-workspace` | 确认 `cleanup.complete` 且窗口已关闭后删除 | 启动只诊断可能遗留的描述文件，保留原文件 |
| `ide/recovery/` 完整草稿备份 | 保留供取回与离线归档 | 保留 |
| 安装扩展、用户设置、共享扩展数据 | 保留 | 保留 |
| 工作台 workspace storage | 由工作台管理，不猜测哈希路径或删除整个 user-data | 保留 |
| 用户工作目录和项目文件 | 不改动 | 不改动 |

启动取得数据目录锁后，只检查私有 `views` 目录中以规范 viewId 命名的普通描述文件，不跟随符号链接，不扫描用户目录，诊断不带路径或 view ID。取得锁和终止进程都不等于干净退出（例如 SIGKILL）；缺少持久的失活证明与可安全恢复的证据时，不能自动删除遗留描述文件。

显式关闭继续调用 VS Code 保存/放弃/取消；取消保留窗口。控制不可达或结果未知时，用户可明确确认强制关闭，界面说明未保存内容风险。强制关闭仍等待真实资源退出证明，不能把超时记为 CLOSED。

标签页关闭只撤回证明，不等同于主动销毁。最后有效证明后约 10 分钟到期，仅在证明干净或完整可恢复备份已持久化时自动回收。无法观察的编辑器、untitled 文档、备份失败或额度不足都延后；Windows 的不可安全导出场景继续保留现场。最后窗口、预约和数据流均退出后，空闲 1 分钟停止主服务。

Environment 的[窗口清单](modules/ide.md#管理-api)按需读取当前账号的已确认绑定，区分本标签页和其他标签页。用户可查看目录末段、状态和回收延后提示；恢复或关闭仍须满足绑定校验。列表不触发启动、续租或抢占。

## 实时事件：只更新发生变化的行

每个标签页保持一条 `/ws/events`，按资源复用订阅。Workspace 目录树与 Thread 执行树是不同查询，不能因为一个 Thread 更新而让所有已打开 pane 重读。

- 普通 Thread 状态变化投递公开执行根的完整单行摘要；私有子执行映射到公开根，不泄露内部根。
- 目录版本相同且目标行存在时可跨多个 Thread 版本应用摘要；不要求 +1 连续版本。
- 旧版本丢弃，完全相同摘要去重；同版本但子执行状态改变的合法摘要仍更新。
- HTTP 在途读取结束时合并期间更新过的行，迟到基线不覆盖新事件。
- 目录拓扑变化、缺基线/目标行、较新目录版本、resync 或断线恢复才重新读取完整树。
- 数据库投影在有界串行发布路径执行，不阻塞 LISTEN 回调；无订阅不做重投影，过载或失败转 resync。
- 按[共享 Workspace 成员方案](workspace-membership.md#实时撤权与客户端状态)同步「我的空间」：分配或移除只刷新当事人的列表，空间元数据变化刷新现成员的列表。发送端在交付受保护帧前按主库当前权限最终准入；通知仅用于加速失效。客户端丢弃失权正文、缓存与订阅，个人草稿及未知请求不转交或自动重发。

普通 Thread 状态变化不额外请求 Workspace tree；结构变化仍读取完整树。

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

普通图片由系统设置 `storageMedia.imageTier` 提供默认档位，V1 空库初始化为 `1080P`；Composer 读取该设置，不放大小图，单图可选 `720P`、`1080P`、`ORIGINAL`。服务端在接受消息时补齐缺省档位，已选档位和已冻结历史不会因默认值变更而覆盖；`read` 工具独立使用 `1080P`。详见 [Platform 图片输入](modules/platform.md#storageblob-与-resource)。

有效图片预算取系统配置（默认 20）与模型已知上限的较小值。前端提示已知限制；服务端以实际接受和省略结果为准。

Studio 在空库初始化时创建首个管理员。用户名由 `KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME` 指定，默认 `kkstudio`，不会重命名已有管理员。首次登录预填可编辑用户名，锁屏显示实际账号。NAS Compose 透传初始化账号配置。

## 工作台主题与启动外观

`KK Studio Dark` 通过 VS Code 原生主题机制应用工作台颜色；iframe 遮罩负责工作台就绪前的页面外观。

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

### 桌面预览与受管运行时

本地预览扩展为 `kk-studio.kk-studio-theme-preview`，主题名 `KK Studio Dark`。它只贡献主题，没有 JS 入口、activationEvents、命令、运行依赖或网络请求；语法基线从本机 VS Code 1.148.0 的内建主题固定提取，保留 MIT 来源与校验值。预览限制在匹配版本范围，不能据此声称受管 code-server 已视觉验收。

离线构建输出 VSIX、完整主题 JSON，以及仅工作台颜色的 `workbench.colorCustomizations` JSON。隔离预览可使用独立设置体验 10px 编辑器滚动条和紧凑布局；这两项不写进 VSIX，也不改变 Explorer 和终端的滚动条宽度。详细命令、预览和撤销见 [主题预览使用说明](../scripts/dev/preview/vscode-theme/README.md)。使用覆盖 JSON 时须合并而不是替换整个 settings；高对比主题应保留原生策略，不把普通深色覆盖全局套到它上面。

Daemon [打包流程](operations/development-and-testing.md#daemon-安装与发行归档回归)从固定的 `4.146.0-kk.1` 上游资产派生受管运行时，以其内建 VS Code `1.146.0` 的颜色注册键和语法为准，不使用桌面预览的 `1.148.0` 资产。构建期写入主题贡献、启动配色和 T4 接线。

同一 Environment 下的 view 共享 code-server 用户级设置。受管启动（shared boot）只为受管路由提供配置默认值、启动色和 HTML 初始背景，不直接写入共享的 `User/settings.json`，也不修改项目的 `.vscode/settings.json`。显式用户主题保留；工作区主题设置可覆盖该窗口的选择。初始 HTML 尚不知道最终偏好，显式浅色主题也可能先显示受管启动底色，原生工作台仍按实际选择呈现。
