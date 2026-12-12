# Mux 线协议

Mux 把一条可靠有序的承载连接切成多条互不阻塞的逻辑流。浏览器、Studio 与 Daemon 之间的长连接都使用这一份协议：Java 由 `mux` 模块实现，Go 由 Daemon 的 mux 包实现，浏览器由前端平台层实现。三端按本文和 [golden 夹具](../../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json) 逐字节一致。整体位置见[系统设计](../system-design.md)与[重构方案 §8](../architecture-refactor.md#8-通信)。

Mux 只负责定界、加密、流生命周期和流控，不解释用户、角色、空间或业务命令。业务含义由每种流的所属模块定义；流关闭不代表业务完成，业务结果由各流的操作回执判定。

## 记录与承载

承载是字节流。字节流由连续的**记录**组成：

```text
record = length(u16, 大端) | body(length 字节)，1 ≤ length ≤ 65535
```

| 承载 | 记录体 |
| --- | --- |
| 浏览器 ↔ Studio（`/ws/client`），明文 profile | 恰好一个 Mux 帧 |
| Daemon ↔ Studio（`/ws/daemon`）、点对点内层连接，Noise profile | 握手消息，或恰好一个 Mux 帧加密后的密文 |

发送方在 WebSocket 与 DataChannel 上每条承载消息只放一条完整记录。接收方必须把承载当字节流解析：记录可能被拆开或合并到达，`relay` 流中继的内层字节可以在任意位置切片。一条记录只承载一个帧，帧不跨记录、记录不合并多个帧。DataChannel 使用可靠、有序的二进制消息；发送上限取 SCTP 协商允许的消息大小与 65,537 字节的较小值，含长度前缀。应用流的字节内容不依赖 DATA 切片大小。

## Noise profile

| 项 | 取值 |
| --- | --- |
| 协议名 | `Noise_IK_25519_ChaChaPoly_SHA256` |
| prologue | ASCII `kk-studio-mux/1` |
| 发起方 | 打开 Noise 承载的一方：Daemon（连 Studio）或端到端连接的发起方（浏览器或 Daemon） |
| 握手消息载荷 | 必须为空；非空即关闭连接 |
| 握手超时 | 10 秒 |

1. 第一条记录是发起方的握手消息 `e, es, s, ss`（96 字节），第二条是响应方的 `e, ee, se`（48 字节）。握手消息本身不改变任何业务状态，包括在线路由和公钥登记。
2. 握手完成后，每条记录体是一个帧经 ChaChaPoly 加密后的密文，长度为帧长加 16 字节认证标签，不超过 65535 字节。nonce 按 Noise 规范逐条递增；不支持 rekey，nonce 用尽前关闭连接。解密失败即关闭连接。
3. 发起方的第一个帧必须是 `AUTH`。Daemon ↔ Studio 的 `AUTH` 携带 `REGISTER`，Studio 校验注册和协议版本后以 `AUTH_ACK` 返回路由代次；注册暂缓时回 `GOAWAY(UNAVAILABLE)`，Daemon 保留凭据并退避重连。端到端连接的 `AUTH` 载荷必须为空，目标 Daemon 仅在发起方静态公钥有有效 connection grant 时回 `AUTH_ACK`。认证拒绝回 `GOAWAY(UNAUTHORIZED)` 并关闭。`AUTH_ACK` 之前双方只能发送 `AUTH`、`AUTH_ACK` 与 `GOAWAY`；认证在 10 秒内未完成即关闭。
4. 各端在握手材料和传输密钥不再使用时清零其可直接访问的副本。Go 使用的 `flynn/noise` 不提供内部对称状态的清零接口；运行时和密码库的其他内部副本不在此保证内。

`AUTH` 与 `AUTH_ACK` 的载荷由连接类型定义：Daemon ↔ Studio 注册携带 `REGISTER`；端到端 Noise 连接（经 Studio relay 或 P2P DataChannel）双方载荷为空，身份由 Noise 静态公钥证明，授权依据目标 Daemon 已应用的 connection grant。浏览器 ↔ Studio 的明文 `/ws/client` 在 WebSocket 升级时完成 Cookie 与同源认证，不使用 Noise `AUTH`。

## 帧

帧头 12 字节，全部大端：

```text
version(u8) = 1 | type(u8) | flags(u8) | priority(u8) | streamId(u32) | length(u32) | payload(length 字节)
```

帧头的 `length` 必须等于记录体（明文）或解密后明文的长度减 12。

| 代码 | 类型 | streamId | 载荷 | 约束 |
| --- | --- | --- | --- | --- |
| `0x00` | `DATA` | ≠ 0 | 1–16384 字节应用数据 | 计入流控；不允许空载荷 |
| `0x01` | `OPEN` | ≠ 0 | `nameLength(u8) \| name \| params` | `name` 为 1–32 字节，只含小写字母、数字与 `-`；`params` 由流类型定义，Mux 不解析 |
| `0x02` | `OPEN_ACK` | ≠ 0 | 流类型定义的参数，可为空 | 表示对端已受理该流 |
| `0x03` | `FIN` | ≠ 0 | 空 | 半关闭发送方向 |
| `0x04` | `RST` | ≠ 0 | `code(u32) \| reason` | 双向终止该流 |
| `0x05` | `WINDOW_UPDATE` | 任意 | `increment(u32)` | 1 ≤ increment ≤ 2³¹−1；`streamId=0` 为连接级 |
| `0x06` | `PING` | = 0 | 8 字节 | `flags=0x01` 表示应答，原样回传 8 字节 |
| `0x07` | `GOAWAY` | = 0 | `lastPeerStreamId(u32) \| code(u32) \| reason` | 停止接纳新流 |
| `0x08` | `AUTH` | = 0 | 连接所属模块定义 | 仅 Noise profile |
| `0x09` | `AUTH_ACK` | = 0 | 连接所属模块定义，可为空 | 仅 Noise profile |

- `flags` 默认为 0；只有 `PING` 应答和 `streamId=0` 的批量 `WINDOW_UPDATE` 使用 `0x01`。
- `priority` 是流的调度级别：0 控制、1 交互、2 批量。只有 `OPEN` 与 `DATA` 可以携带非 0 值，且 `DATA` 必须沿用该流 `OPEN` 的级别；其余帧必须为 0。
- `reason` 必须是合法 UTF-8，最长 256 字节，可为空。未知错误码按错误处理并保留原值上报。
- 未知版本或类型、长度不符、载荷格式错误、`streamId` 位置不符、越界的 `flags` 或 `priority`，都是连接级 `PROTOCOL_ERROR`：发送 `GOAWAY` 后关闭承载。

## 流

**编号。** 连接发起方打开的流使用奇数编号（从 1 开始），响应方使用偶数编号（从 2 开始）；每次加 2，不跳号、不重用。发送方在把 `OPEN` 写入连接时才分配编号。收到奇偶不符或不等于该方向上一个编号加 2 的 `OPEN`，或指向大于该方向最近 `OPEN` 编号的其他帧，都是 `PROTOCOL_ERROR`；不大于该编号且不再活跃的流按已关闭处理。编号用尽时发送 `GOAWAY` 并重建连接。

**受理。** 对端回 `OPEN_ACK` 表示受理，回 `RST` 表示拒绝。打开方可以在收到 `OPEN_ACK` 前、在初始窗口内先发 `DATA`；流被拒绝时这些数据作废。每个连接上由对端打开、尚未关闭的流最多 128 条，超出时以 `RST(TOO_MANY_STREAMS)` 拒绝，不关闭连接；打开方自己也不应超过这个数量。活跃流上对端 `FIN` 之后又收到其 `DATA` 或 `FIN`、收到指向对端自己打开的流的 `OPEN_ACK`、重复的 `OPEN_ACK`，都是 `PROTOCOL_ERROR`。打开方需要的参数通过 `OPEN` 传递，受理方的校验必须基于连接认证得到的可信身份和当前授权，不能信任 `OPEN` 参数自报的范围。

**关闭。** `FIN` 表示发送方不再发 `DATA`；双方都发出 `FIN` 后流关闭并释放。`RST` 立即双向关闭。流关闭后到达的 `DATA` 仍计入连接窗口，接收方丢弃并归还连接额度；其他帧忽略。连接断开时所有流随之关闭。

| 错误码 | 名称 | 含义 |
| --- | --- | --- |
| 0 | `NO_ERROR` | 正常关闭 |
| 1 | `PROTOCOL_ERROR` | 违反本协议 |
| 2 | `INTERNAL_ERROR` | 本端内部错误 |
| 3 | `FLOW_CONTROL_ERROR` | 超出窗口或窗口溢出 |
| 4 | `STREAM_CLOSED` | 流已关闭 |
| 5 | `REFUSED_STREAM` | 流未被处理，可在别处重试 |
| 6 | `CANCEL` | 不再需要该流 |
| 7 | `UNAUTHORIZED` | 认证或授权失败 |
| 8 | `UNSUPPORTED_STREAM_TYPE` | 不支持该流类型 |
| 9 | `TOO_MANY_STREAMS` | 超出并发流上限，未被处理 |
| 10 | `TIMEOUT` | 握手、认证或保活超时 |
| 11 | `UNAVAILABLE` | Daemon 注册暂缓；可退避后重连 |

`GOAWAY` 的 `lastPeerStreamId` 是发送方已受理（已发出 `OPEN_ACK`）的对端最大流编号。接收方只接受为 0、或为本端已分配且不大于本端最近分配编号的截点；同一连接上后续 `GOAWAY` 的截点不得大于之前的截点。其他值是 `PROTOCOL_ERROR`。发送 `GOAWAY` 时尚未受理的对端流、以及之后到达的 `OPEN`，都以 `RST(REFUSED_STREAM)` 拒绝；收到 `GOAWAY` 的一方把自己打开、编号大于截点的流视为未处理。发送 `GOAWAY` 后，发送方等待已受理的流结束，最长 30 秒后关闭承载。握手失败、解密失败、握手或认证超时时直接关闭承载，不发送 `GOAWAY`。只有 `REFUSED_STREAM`、`TOO_MANY_STREAMS` 与超出 `lastPeerStreamId` 的流可以重新打开；其他中断由流类型的操作回执对账，不由 Mux 自动重试。

## 流控与调度

只有 `DATA` 载荷计入流控。每个方向独立计量：每条流初始有 256 KiB，整条连接初始有 1 MiB，且该方向的所有级别 2 流额外共享 256 KiB 批量额度。选帧时扣除相应额度，发送量受各适用窗口共同限制。接收方按以下规则归还额度：

| `WINDOW_UPDATE` | 归还时机与额度 |
| --- | --- |
| `streamId=0, flags=0` | 非批量数据进入流缓冲或被丢弃时，只归还连接额度 |
| `streamId=0, flags=0x01` | 批量数据进入流缓冲或被丢弃时，同时归还连接和批量额度，包括已关闭流上迟到的数据 |
| `streamId≠0, flags=0` | 应用读取后，仅归还该流额度 |

`RST` 不自行退回已发出的字节。超出发送窗口、普通窗口增量使额度超过 2³¹−1，或批量窗口增量使额度超过 256 KiB，均为连接级 `FLOW_CONTROL_ERROR`。

非 `DATA` 帧优先发送，但 `FIN` 不越过本流待发的 `DATA`。`DATA` 按级别轮转，0、1、2 每轮的字节配额分别为 8、4、1 × 16 KiB；单帧不超过剩余配额、流控额度或 16 KiB。没有可发流的级别直接跳过，不累积配额，有可发数据的级别继续使用承载；同级内在满足流控的流之间轮转。

承载也施加背压，避免大量已选帧在调度器之外排队。浏览器 WebSocket 写一条记录后等待 `bufferedAmount` 归零；浏览器 DataChannel 把待写记录计入 256 KiB 限额，Go DataChannel 在待发送量超过 256 KiB 时等待，因而最多再多一条记录。这与批量流控窗口、Mux 自身的控制帧队列各自独立。

连续 15 秒没有收发任何帧时发送 `PING`；45 秒没有收到任何帧时，本端以 `TIMEOUT` 直接关闭承载，不等待对端读取 `GOAWAY`。

## 在流上读写消息

流是字节流，消息边界不取决于 `DATA` 边界。需要消息定界的流可以使用三端 Mux 的通用消息读写器：四字节无符号大端长度，后接正文，长度必须在 1 到调用方指定的上限之间。接口读写正文，不解析应用编码。两条消息之间到达 EOF 是正常结束；长度字段或正文未读完便到达 EOF 是截断错误。

## 流类型

| 名称 | 连接 | 打开方 | 级别 | 用途 |
| --- | --- | --- | --- | --- |
| `events` | 浏览器 ↔ Studio | 浏览器 | 1 | 订阅、快照与增量 |
| `rpc` | Studio ↔ Studio | 请求节点 | 1 | 有界的节点间请求与响应 |
| `control` | Daemon ↔ Studio | Daemon，认证后打开且仅一条 | 0 | 心跳、基础配置、更新、授权及 P2P 信令 |
| `capabilities` | Daemon ↔ Studio | Studio，收到 READY 后 | 0 | 能力协商、宿主工具调用、执行期 RPC、IDE 与 Local 回合控制 |
| `ide-http` | Studio ↔ Studio、Daemon ↔ Studio | IDE 网关入口节点；owner 节点 | 1 | 一次 IDE HTTP 请求与响应 |
| `agent-turn` | Daemon ↔ Studio | Studio | 1 | 单个 Local 回合的事件流 |
| `relay` | 浏览器/Daemon 与 Studio 的连接 | 需要中转的一端，Studio 在目标连接上再打开一条 | 1 | 承载端到端连接的字节 |
| `file` | 端到端浏览器/Daemon 连接 | 发起方 | 2 | 文件上传、下载与复制 |
| `exec` | Daemon 间端到端连接 | 发起方 | 2 | 跨环境命令 |
| `ide-data` | 浏览器与 Daemon 端到端连接 | 浏览器 | 1 | VS Code 数据连接 |

`rpc` 的 OPEN 参数是注册的 ASCII procedure 名，ACK 为空。每个方向发送一个四字节长度前缀的消息后半关闭；请求是 procedure 定义的 JSON，响应消息以 `0`（类型化 JSON 结果）或 `1`（JSON 错误 code 和 message）开头。调用方对打开流、写请求和读完响应使用同一个截止时间；RPC 本身不重发请求。

`relay` 流的 `DATA` 承载端到端连接的原始字节；内层 Noise IK 与 Mux 在两个端点间运行，有自己的流编号与流控。中转方只按顺序泵送字节，不解析、不缓存超出流窗口的数据，内外两层流控相互独立。端到端 `OPEN` 的 `EndToEndOpen` 含流引用、binding epoch（IDE）和能力参数；Daemon 按已应用 grant 校验类型、引用与 epoch。grant 参数是能力授权的权威来源，`OPEN` 参数只描述请求。

`file` 的 `OPEN` 参数为 `FileOpen`，`OPEN_ACK` 载荷为 `FileReply`；最终回执以一条 4 字节大端长度前缀消息发送后 FIN。`exec` 的 `OPEN` 参数为 `ExecOpen`，grant/`EndToEndOpen.reference` 才是操作 ID，`ExecOpen.operation_id` 不作授权依据；执行续期仍由 `ExecRenew` 表达。`ide-data` 的参数为 `IdeDataOpen`。

## 授权、中继与 P2P 建连

Studio 为每张目标 Daemon 的授权表下发 connection grant 和按流类型、操作/视图引用限定的 stream grant。授权主体是 32 字节 X25519 静态公钥；connection grant 的 stream type/reference 为空，stream grant 的类型为 `file`、`exec` 或 `ide-data`。每个 grant 在 Daemon 应用更新后的单调时钟 10 分钟到期；Studio 以递增序号更新并等待 `GRANT_ACK`，请求方只有在确认后才可继续。每 60 秒续期，权限丢失时撤销；grant 到期或撤销会重置对应流，connection grant 到期或撤销会关闭主体的端到端连接。

```mermaid
sequenceDiagram
    participant B as 浏览器标签页 / Daemon 发起方
    participant S as Studio
    participant T as 目标 Daemon
    B->>S: 申请操作 / 连接授权
    S->>T: GRANT_UPDATE（connection + stream grants）
    T-->>S: GRANT_ACK(sequence)
    S-->>B: 返回目标实例、公钥与 P2P 网络参数
    B->>S: OPEN relay（目标 Environment 与实例）
    S->>T: OPEN relay（参数为空）
    B->>T: Noise IK + Mux（空 AUTH；核验 connection grant）
    B->>T: OPEN file / exec / ide-data
    T-->>B: 仅匹配 stream grant 时 OPEN_ACK
    opt P2P 可用且策略允许
        B->>S: P2P offer
        S->>T: P2P_SIGNAL（offer、peer key、network）
        T-->>S: P2P answer
        S-->>B: P2P answer
        B->>T: 新 Noise IK + Mux DataChannel
        Note over B,T: 新流走 P2P，IDE 持久连接重连<br/>relay 发 GOAWAY，等待在途文件与命令结束
    end
```

relay OPEN 参数是 `RelayOpen{environment_id, daemon_instance_id}`。Studio 把它路由到目标当前 owner 节点，并在目标 Daemon 连接上打开空参数 relay；目标实例已变化时以 `RST REFUSED_STREAM`、reason `TARGET_CHANGED` 拒绝，授权不匹配时以 `UNAUTHORIZED` 拒绝。最多跨一个 Studio 节点转发。relay 只搬运端到端 Noise 字节。

浏览器在 ICE 收集完成或 1 秒窗口到期时随 SDP 一次发送已有候选；若尚无候选，则继续等待收集完成或建连超时，不发送空候选 offer。

连接按端点复用：首次使用先建立 relay，P2P 在后台尝试；DataChannel 使用可靠、有序的 `kk-studio-mux`，运行新的 Noise IK + Mux 会话。每条对等连接同时最多进行一次 P2P 升级。升级期间收到 relay 的 `GOAWAY` 时，发起方等待升级结果，不重拨 relay，也不另发 offer。

Mux 流不跨会话迁移。切换路线时，已开的 `file` 和 `exec` 流在原会话完成或随断线关闭；稳定路线在 `Relay` 与 `P2P` 之间切换时，浏览器关闭仍走另一条路线的所有 `ide-data` 流，由受管工作台重连。P2P 断开时仍有需求则重建 relay，并按 30 秒起、最长 5 分钟的退避重试 P2P；无流 60 秒后发送 `GOAWAY` 释放端到端连接。环境设为 relay-only 且操作者非 owner 时不允许 P2P；Daemon ↔ Daemon 时还检查源 Environment。STUN URL 与 Daemon UDP 端口由 Studio 网络设置下发；端口为 0 时随机选取，固定端口供同一 Daemon 的 P2P 连接共用。

## 一致性验证

三端实现都必须通过同一组夹具：

- [frames.json](../../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json)：合法帧的编码与解码逐字节一致；`invalid` 中的记录解码为连接级错误。
- [noise-ik-cacophony.json](../../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json)：来自独立实现 cacophony 的 `Noise_IK_25519_ChaChaPoly_SHA256` 向量（公有领域），验证握手、握手哈希与传输密文。

在此之上，各端分别以会话测试覆盖编号、受理、半关闭、流控、保活与 `GOAWAY` 的状态转换；跨端测试让 Java、Go、浏览器实现互相建立连接，并覆盖最大合法帧、慢消费者与 `relay` 嵌套。
