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
| 发起方 | 打开承载的一方：Daemon（连 Studio）、浏览器或发起复制的 Daemon（点对点） |
| 握手消息载荷 | 必须为空；非空即关闭连接 |
| 握手超时 | 10 秒 |

1. 第一条记录是发起方的握手消息 `e, es, s, ss`（96 字节），第二条是响应方的 `e, ee, se`（48 字节）。握手消息本身不改变任何业务状态，包括在线路由、公钥登记和一次性票据。
2. 握手完成后，每条记录体是一个帧经 ChaChaPoly 加密后的密文，长度为帧长加 16 字节认证标签，不超过 65535 字节。nonce 按 Noise 规范逐条递增；不支持 rekey，nonce 用尽前关闭连接。解密失败即关闭连接。
3. 发起方的第一个帧必须是 `AUTH`。响应方受理后回 `AUTH_ACK`；认证或协议版本拒绝时发送 `GOAWAY(UNAUTHORIZED)` 并关闭。仅 Daemon 注册准入暂缓时改发 `GOAWAY(UNAVAILABLE)`，Daemon 保留凭据并退避重连。`AUTH_ACK` 之前双方只能发送 `AUTH`、`AUTH_ACK` 与 `GOAWAY`；认证在 10 秒内未完成即关闭。
4. 各端在握手材料和传输密钥不再使用时清零其可直接访问的副本。Go 使用的 `flynn/noise` 不提供内部对称状态的清零接口；运行时和密码库的其他内部副本不在此保证内。

`AUTH` 与 `AUTH_ACK` 的载荷由连接所属模块定义：Daemon 连接携带 `REGISTER`，点对点连接携带 Studio 签发的单次票据。明文 profile 在 WebSocket 升级时已完成 Cookie 与同源认证，不使用 `AUTH`，升级成功即可开流。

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

- `flags` 只在 `PING` 上可为 `0x01`，其余帧必须为 0。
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

只有 `DATA` 载荷计入流控。每条流在每个方向的初始窗口为 262144 字节，连接级初始窗口为 1048576 字节；发送量不得超过当前流额度与连接额度中的较小者。接收方在数据从连接缓冲移入流缓冲（或被丢弃）时归还连接额度，在应用读取后归还流额度，同一目标待发的 `WINDOW_UPDATE` 可以合并。发送方超出窗口，或当前可用额度加上 `increment` 超过 2³¹−1，都是连接级 `FLOW_CONTROL_ERROR`。

单个 `DATA` 的载荷取 16384 字节与承载上限中的较小值：承载上限要扣除 2 字节记录长度、12 字节帧头，Noise profile 再扣除 16 字节认证标签。应用消息由流类型自行定界，可以跨越多个 `DATA`。

非 `DATA` 帧不计入流控，发送时优先于所有 `DATA`；`DATA` 按级别从低到高发送，同级流轮转。每端为控制帧保留独立的出站队列，最多 1024 帧；对端长期不读导致队列溢出时关闭连接。连续 15 秒没有收发任何帧时发送 `PING`；45 秒没有收到任何帧时，本端以 `TIMEOUT` 直接关闭承载，不等待对端读取 `GOAWAY`。

## 流类型

| 名称 | 连接 | 打开方 | 级别 | 用途 |
| --- | --- | --- | --- | --- |
| `events` | 浏览器 ↔ Studio | 浏览器 | 1 | 订阅、快照与增量 |
| `rpc` | Studio ↔ Studio | 请求节点 | 1 | 有界的节点间请求与响应 |
| `control` | Daemon ↔ Studio | Daemon，认证后打开且仅一条 | 0 | 心跳、配置、能力调用、IDE 控制、更新、Local 回合控制 |
| `agent-turn` | Daemon ↔ Studio | Studio | 1 | 单个 Local 回合的事件流 |
| `ide` | Daemon ↔ Studio | Studio | 1 | 一次 IDE HTTP 请求或 WebSocket 会话 |
| `relay` | 任一 Studio 连接 | 需要中转的一端，Studio 在对端连接上再打开一条 | 1 | 承载端到端内层连接的字节 |
| `file` | 点对点内层连接 | 发起方 | 2 | 文件上传、下载与复制 |
| `exec` | Daemon 间内层连接 | 发起方 | 2 | 跨环境命令 |

`rpc` 的 OPEN 参数是注册的 ASCII procedure 名，ACK 为空。每个方向发送一个四字节长度前缀的消息后半关闭；请求是 procedure 定义的 JSON，响应消息以 `0`（类型化 JSON 结果）或 `1`（JSON 错误 code 和 message）开头。调用方对打开流、写请求和读完响应使用同一个截止时间；RPC 本身不重发请求。

`relay` 流的 `DATA` 承载内层连接的原始字节；内层连接在两个端点之间运行完整的 Noise profile，有自己的流编号与流控。中转方只按顺序泵送字节，不解析、不缓存超出流窗口的数据，内外两层流控相互独立。

点对点发起方可在外层 `relay` OPEN 请求中声明 `rtc: true`。具备直连信令时，外层 ACK 携带 `{stunUrls}`，同一票据引用上的 SDP offer/answer 分别经浏览器 `events` 流或 Daemon `control` 流转发；ICE 候选包含在 SDP 中，不传票据秘密。发起方在外层流写一个选择字节（`0` 中转、`1` 直连），然后仅在选中承载上开始内层 Noise IK 和 `AUTH`。直连期间外层流只用于授权生命周期；外层关闭即结束直连。空 ACK 直接使用中转，无选择字节。

## 一致性验证

三端实现都必须通过同一组夹具：

- [frames.json](../../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json)：合法帧的编码与解码逐字节一致；`invalid` 中的记录解码为连接级错误。
- [noise-ik-cacophony.json](../../mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json)：来自独立实现 cacophony 的 `Noise_IK_25519_ChaChaPoly_SHA256` 向量（公有领域），验证握手、握手哈希与传输密文。

在此之上，各端分别以会话测试覆盖编号、受理、半关闭、流控、保活与 `GOAWAY` 的状态转换；跨端测试让 Java、Go、浏览器实现互相建立连接，并覆盖最大合法帧、慢消费者与 `relay` 嵌套。
