# Mux 线协议

Mux 让多项业务共用一条连接。例如，Daemon 向 Server 发送心跳时，同一连接上可能正在中继大文件。两者各用一条逻辑流，分别控制可发送的数据量，调度器优先发送控制消息。

Mux 在**单条可靠有序连接**（WebSocket、WebRTC DataChannel 或中继流）上切分出每侧最多 **128** 条独立流控、按优先级调度的逻辑流，并可选内置端到端 Noise 加密。Java（[`server/mux`](../server/mux/pom.xml)）、Go（[`environment/internal/mux`](../environment/internal/mux/)）与 TypeScript（[`client/web/src/platform/mux`](../client/web/src/platform/mux)）三端按本文及 Golden 测试夹具逐字节一致。

> **职责边界**：Mux 只负责记录定界、可选加密、开流关流、流控与优先级调度，**不解释业务语义**；某条流关闭不代表业务成功，业务结果始终由上层协议回执判定。

```mermaid
---
title: 发送分层
---
flowchart TD
  App["上层业务流（10 类）"] --> Stream["逻辑流复用（每侧 ≤ 128）"]
  Stream --> Sched["三层流控与加权调度（8:4:1）"]
  Sched --> Frame["12 B 帧头 + 载荷<br>数据载荷 ≤ 16 KiB"]
  Frame --> Sec{"是否启用端到端加密"}
  Sec -- "明文 Profile" --> Rec["2B 大端长度前缀记录"]
  Sec -- "Noise IK Profile" --> Noise["ChaChaPoly 密文 + 16B 标签"]
  Noise --> Rec
  Rec --> Carrier["底层连接<br>WebSocket / WebRTC<br>Relay 流"]
```

发送时从上往下读图。接收时反过来：先拆记录，再读帧头确认流号，最后在各条流内拼业务消息。一次底层读取不一定得到一条完整记录。

## 记录定界与 Noise 加密 Profile

### 按连接选择模式

所有数据在底层连接上按连续记录切分：`record = length(2 字节大端无符号整数) | body(length 字节)`，`length` 范围 `1..65535`。发送方按完整记录发包，接收方按字节流重组，记录边界不依赖底层分片或中继切片。使用 WebRTC DataChannel 时，单条记录上限取 `min(sctp.maxMessageSize, 65537)` 且协商上限不得低于 **98 字节**（2B 长度头 + 96B 握手首包）。

- **明文 Profile**：用于浏览器 ↔ Server（`/ws/client`，HTTPS 部署由外层 TLS 加密，HTTP 部署无此保护）与 Server ↔ Server（`/ws/cluster`，依赖强制内部 TLS + HMAC），不走 Noise 握手与 `AUTH`。
- **Noise IK Profile**：用于 Server ↔ Daemon、浏览器 ↔ Daemon、Daemon ↔ Daemon。以浏览器传文件为例，外层 `/ws/client` 上的 `relay` 流传输内层加密记录。Server 转发这些字节，不在外层解析 `file` 帧。

### 从握手到允许开流

| 参数 | 精确规范 |
| --- | --- |
| **套件与标识** | `Noise_IK_25519_ChaChaPoly_SHA256`，prologue 固定为 ASCII `kk-studio-mux/1` |
| **握手（超时 10 秒）** | 发起方发 `e, es, s, ss`（96B）→ 响应方回 `e, ee, se`（48B）；握手载荷必须为空且不改变业务状态 |
| **密文与安全退出** | 每条记录为整帧密文 + 16B 认证标签（记录体 ≤ 65535 B，不含长度头）；不支持 rekey，nonce 耗尽前主动关闭；任一解密失败立即断连 |
| **认证首帧（超时 10 秒）** | 握手后发起方先发 `AUTH`，认证完成前只允许 `AUTH`、`AUTH_ACK`、`GOAWAY` |

认证内容由上层决定：

- **Daemon 注册**：`AUTH` 携带 `Register`，`AUTH_ACK` 携带 `RegisterAck`（含路由代次和部署 UUID，Mux 不解释字段）。
- **对等会话**：`AUTH` 为空。目标 Daemon 要求对端静态公钥持有有效连接授权；直连时还要匹配信令指定的公钥。通过才返回空 `AUTH_ACK`，认证拒绝返回 `GOAWAY(UNAUTHORIZED)`。

### 记录能装多少数据

握手后每条记录装一个完整帧。设底层允许的完整记录长度为 `R`（含长度头，最多 65,537 字节），先从 `R` 扣除 2 字节长度头和 12 字节帧头；加密模式再扣 16 字节标签。`OPEN` 的名称长度、名称和参数要一起放进剩余空间。`DATA` 还受 16 KiB 和可用窗口限制。

例如，WebRTC 协商值恰为 98 字节时，首包刚好能发，加密 `DATA` 每帧最多只有 **68 字节**。业务消息不必缩到 68 字节，可拆成多帧。

## 帧格式、错误码与并发上限

每个 Mux 帧有固定 **12 字节**大端帧头：`version(1B)=1 | type(1B) | flags(1B) | priority(1B) | streamId(4B) | length(4B) | payload`。`length` 只计载荷字节，必须与该记录解密后（明文模式直接读取）的帧头后剩余长度一致。Mux 帧头版本与 Daemon 注册时校验的控制协议版本独立。仅 `OPEN` 和 `DATA` 可设非零优先级；只有 `PING` 和连接级 `WINDOW_UPDATE` 可设 `flags=0x01`，其余标志位必须为零。

| 类型码 | 帧名 | `streamId` | 载荷与语义 |
| --- | --- | --- | --- |
| `0x00` | `DATA` | `≠ 0` | `1..16384` 字节业务数据；计入流控窗口，沿用本流 `OPEN` 时的优先级（`0\|1\|2`） |
| `0x01` | `OPEN` | `≠ 0` | `nameLength(1B) \| name(1..32B [a-z0-9-]) \| params`；发起方用奇数（1 起），响应方用偶数（2 起），步长 2 |
| `0x02` | `OPEN_ACK` | `≠ 0` | 业务定义的应答参数（可空），表示对端已受理开流 |
| `0x03` | `FIN` | `≠ 0` | 空载荷；半关闭本端发送方向，双方均 `FIN` 后释放流 |
| `0x04` | `RST` | `≠ 0` | `code(4B) \| reason(≤256B UTF-8)`；立即双向中止该流 |
| `0x05` | `WINDOW_UPDATE` | 任意 | `increment(4B)`（`1..2³¹−1`）；`streamId=0` 且 `flags=0x01` 表示同步归还批量额度 |
| `0x06` | `PING` | `= 0` | 8 字节载荷；`flags=0x01` 为 Pong 应答原样回传 |
| `0x07` | `GOAWAY` | `= 0` | `lastPeerStreamId(4B) \| code(4B) \| reason(≤256B UTF-8)`；此后双方都不再开新流，在途流继续排空 |
| `0x08` / `0x09` | `AUTH` / `AUTH_ACK` | `= 0` | 仅在 Noise Profile 认证阶段使用 |

### 标准错误码与拒绝范围

| 类别 | 代码 |
| --- | --- |
| 连接与协议 | `0 NO_ERROR`、`1 PROTOCOL_ERROR`、`2 INTERNAL_ERROR`、`3 FLOW_CONTROL_ERROR` |
| 流状态 | `4 STREAM_CLOSED`、`5 REFUSED_STREAM`、`6 CANCEL` |
| 准入 | `7 UNAUTHORIZED`、`8 UNSUPPORTED_STREAM_TYPE`、`9 TOO_MANY_STREAMS` |
| 可用性 | `10 TIMEOUT`、`11 UNAVAILABLE` |

作用范围看帧类型：`RST` 中止单流，`GOAWAY` 停止整条连接上的新流。对端同时未关闭的流上限 **128**，超限只回 `RST(TOO_MANY_STREAMS)`。待发控制帧队列上限 **1024**。违反帧格式、标志位或编号规则触发连接级 `PROTOCOL_ERROR`。

## 一条流何时可以发、何时算读完

流号按各自奇偶序列连续分配，拒绝的编号也不复用。以下是开流方不等确认就发完请求的合法例子。

```mermaid
---
title: 半关闭
---
sequenceDiagram
  participant A as 开流方
  participant B as 接收方
  A->>B: OPEN
  A->>B: DATA（请求）
  A->>B: FIN（请求结束）
  B-->>A: OPEN_ACK
  B-->>A: DATA（响应）
  B-->>A: FIN（响应结束）
```

开流方可在 `OPEN_ACK` 前发送 `DATA` 或 `FIN`，接收方须先确认再发回数据或 `FIN`。活动流上重复确认、重复 `FIN`、同方向 `FIN` 后继续发送数据均为连接级协议错误。

**只有对端的 `FIN` 表示该方向数据完整**。连接中断时，未收到对端 `FIN` 的流以错误结束，不能当作已读完。双方都发了 `FIN` 也仍要检查业务回执。

### 连接排空与重开边界

- **排空边界**：收到的 `GOAWAY.lastPeerStreamId` 必须为 0 或本端已发出的流号，多次通知只允许保持或降低。尚未发出的开流请求与超出边界的本地流按 `REFUSED_STREAM` 结束。
- **排空时限**：关闭连接时，在途流最多再运行 **30 秒**。端到端会话因路线被替换而退役时不限时，在途流运行到各自结束。
- **排空后释放底层通道**：端到端会话的流全部结束后，先结束底层通道的发送方向，保证对端读完最后的回执记录：`relay` 流发 `FIN`，不得用 `RST` 代替；WebRTC 关闭 DataChannel，不得直接关闭 `PeerConnection`。对端也结束后释放底层通道，最多等待 **30 秒**。Server 发起的会话只有一条流，收到对端的最终回执后直接关闭底层通道。

以本端已发出 `1、3、5` 为例，收到边界 `3` 时，流 `5` 被拒，`1、3` 可继续排空；边界本身不证明 `1、3` 的业务结果。

**Mux 不自动重放。** `OPEN` 尚未发出时可另选会话。发出后，只有开流被 `REFUSED_STREAM`、`TOO_MANY_STREAMS` 拒绝或流号超出排空边界，才能按未受理处理。是否重开仍由业务决定；其他中断必须按业务回执对账。

## 流控与调度

### 哪条流还可以发送

窗口表示还可发送的 `DATA` 载荷字节数。发送量不能超过所有适用窗口中的最小值；接收方用 `WINDOW_UPDATE` 归还额度。

| 适用范围 | 初始额度 | 如何归还 |
| --- | --- | --- |
| 每条流 | 256 KiB | 应用消费后按流号归还 |
| 整条连接 | 1 MiB | 收到并处理后按流号 0 归还，不等应用读取 |
| 全部优先级 2 流共享 | 256 KiB | `streamId=0, flags=0x01` 同时归还连接和批量额度，不重复归还连接额度 |

慢消费者可以耗尽自己的流窗口，却不会一直扣住连接额度。已关闭流上迟到的 `DATA` 要丢弃，但仍计入并归还连接窗口，优先级 2 同时计入并归还批量额度。

单流与连接窗口硬上限 `2³¹−1`，批量额度不得补到超过 **256 KiB**。超窗或溢出触发 `FLOW_CONTROL_ERROR`。

### 有额度时谁先发

- **加权轮转调度（WRR）**：控制帧优先于 `DATA`（但 `FIN` 绝不越过本流尚未发出的 `DATA`）。`DATA` 按优先级 **`0（控制）: 1（交互）: 2（批量） = 8 : 4 : 1`**（每份 16 KiB）轮转发送，同优先级内按流公平轮转，空闲级别不积攒历史配额。
- **底层背压与保活超时**：浏览器 WebSocket 等待 `bufferedAmount === 0`，浏览器与 Go 的 WebRTC DataChannel 缓冲门限均为 **256 KiB**。连续 **15 秒**无任何帧收发时主动发 `PING`，连续 **45 秒**未收到任何帧直接以 `TIMEOUT` 断开连接。
- **统一消息定界器**：需要在流内切分消息的业务流共用 4 字节大端无符号长度前缀（`1..maxBytes`），应用协议不依赖底层 `DATA` 帧切分边界。

## 10 类上层业务流索引

| 优先级 | 流名 | 复用所在连接 |
| --- | --- | --- |
| `0`（控制） | `control`、`capabilities` | Daemon ↔ Server（`/ws/daemon`） |
| `1`（交互） | `events` | 浏览器 ↔ Server（`/ws/client`） |
| `1`（交互） | `rpc` | 节点间（`/ws/cluster`） |
| `1`（交互） | `relay` | `/ws/client`、`/ws/daemon`、`/ws/cluster`，不得嵌套开在端到端 Mux 会话上 |
| `1`（交互） | `agent-turn` | Daemon ↔ Server（`/ws/daemon`） |
| `1`（交互） | `ide-http` | `/ws/daemon`，跨节点时经 `/ws/cluster` 转发 |
| `1`（交互） | `ide-data` | 浏览器 ↔ Daemon 端到端连接 |
| `2`（批量） | `file`、`exec` | 浏览器、Server 或 Daemon 到 Daemon 的端到端连接（`exec` 仅跨 Daemon） |

## 跨语言一致性验证

改动分帧或状态机时，对照 [Java 会话](../server/mux/src/main/java/fun/fengwk/kkstudio/mux/MuxSession.java)、[Go 会话](../environment/internal/mux/session.go)和 [TypeScript 会话](../client/web/src/platform/mux/session.ts)。先用三端共享的 Golden 夹具（固定输入和预期字节）核对编码，再验证真实对端能否按预期推进状态。

[互操作验收脚本](../scripts/dev/verify/mux-interop.sh)构建 Go 对端、设置环境变量，运行 Java 和浏览器端 Mux 测试，再执行文件中继集成测试。单独运行 Java 与 Go、TypeScript 与 Go 的互通测试另需设置 `MUX_INTEROP_PEER` 指向 Go 测试程序的绝对路径；未设置时跳过相应互通用例。互通用例覆盖流控、慢消费、`GOAWAY` 排空与 `relay` 嵌套。

- [`frames.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json)：合法帧逐字节一致与非法帧连接级错误判定；
- [`noise-ik-cacophony.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json)：标准 Noise IK 握手与传输向量；
- [`noise-kk-profile.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-kk-profile.json)：`kk-studio-mux/1` prologue 与确定性密文向量。

---

上级：[系统设计](system-design.md)
