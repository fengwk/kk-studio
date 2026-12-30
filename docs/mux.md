# Mux 线协议

Mux 让多项业务共用一条连接。例如，Daemon 向 Server 发送心跳时，同一连接上可能正在中继大文件。两者各用一条逻辑流，分别控制可发送的数据量，调度器优先发送控制消息。

Mux 在**单条可靠有序连接**（WebSocket、WebRTC DataChannel 或中继流）上切分出每侧最多 **128** 条独立流控、按优先级调度的逻辑流，并可选内置端到端 Noise 加密。Java（[`server/mux`](../server/mux/pom.xml)）、Go（[`environment/internal/mux`](../environment/internal/mux/)）与 TypeScript（[`client/web/src/platform/mux`](../client/web/src/platform/mux)）三端按本文及 Golden 测试夹具逐字节一致。

> **职责边界**：Mux 只负责记录定界、可选加密、开流关流、流控与优先级调度，**不解释业务语义**；某条流关闭不代表业务成功，业务结果始终由上层协议回执判定。

```mermaid
---
title: Mux 协议分层
---
flowchart TD
  App["上层业务流（10 类）"] --> Stream["逻辑流复用（≤ 128 并发）"]
  Stream --> Sched["三层流控与加权调度（8:4:1）"]
  Sched --> Frame["12B 帧头 + DATA（≤ 16 KiB）"]
  Frame --> Sec{"是否启用端到端加密"}
  Sec -- "明文 Profile" --> Rec["2B 大端长度前缀记录"]
  Sec -- "Noise IK Profile" --> Noise["ChaChaPoly 密文 + 16B 标签"]
  Noise --> Rec
  Rec --> Carrier["底层连接<br>WebSocket / WebRTC<br>Relay 流"]
```

## 记录定界与 Noise 加密 Profile

所有数据在底层连接上按连续记录切分：`record = length(2 字节大端无符号整数) | body(length 字节)`，`length` 范围 `1..65535`。发送方按完整记录发包，接收方按字节流重组，记录边界不依赖底层分片或中继切片。使用 WebRTC DataChannel 时，单条记录上限取 `min(sctp.maxMessageSize, 65537)` 且协商上限不得低于 **98 字节**（2B 长度头 + 96B 握手首包）。

- **明文 Profile**：用于浏览器 ↔ Server（`/ws/client`，HTTPS 部署由外层 TLS 加密，HTTP 部署无此保护）与 Server ↔ Server（`/ws/cluster`，依赖强制内部 TLS + HMAC），不走 Noise 握手与 `AUTH`。
- **Noise IK Profile**：用于涉及 Environment Daemon 的所有连接（Server ↔ Daemon、浏览器 ↔ Daemon、Daemon ↔ Daemon），保证端到端加密：

| 参数 | 精确规范 |
| --- | --- |
| **套件与标识** | `Noise_IK_25519_ChaChaPoly_SHA256`，prologue 固定为 ASCII `kk-studio-mux/1` |
| **握手（超时 10 秒）** | 发起方发 `e, es, s, ss`（96B）→ 响应方回 `e, ee, se`（48B）；握手载荷必须为空且不改变业务状态 |
| **密文与安全退出** | 每条记录为整帧密文 + 16B 认证标签（总长 ≤ 65535B）；不支持 rekey，nonce 耗尽前主动关闭；任一解密失败立即断连 |
| **认证首帧（超时 10 秒）** | 握手后首帧必须为 `AUTH`（`AUTH_ACK` 前只允许 `AUTH`/`AUTH_ACK`/`GOAWAY`）：Daemon 连 Server 时，`AUTH` 载荷为上层 `Register`，`AUTH_ACK` 载荷为上层 `RegisterAck`（含路由代次和部署 UUID，Mux 不解释字段）；端到端连接 `AUTH` 为空，仅当对端静态公钥持有有效 connection grant 才返回空 `AUTH_ACK`，否则返回 `GOAWAY(UNAUTHORIZED)` |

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

- **12 个标准错误码**：`0 NO_ERROR`、`1 PROTOCOL_ERROR`、`2 INTERNAL_ERROR`、`3 FLOW_CONTROL_ERROR`、`4 STREAM_CLOSED`、`5 REFUSED_STREAM`、`6 CANCEL`、`7 UNAUTHORIZED`、`8 UNSUPPORTED_STREAM_TYPE`、`9 TOO_MANY_STREAMS`、`10 TIMEOUT`、`11 UNAVAILABLE`。
- **开流顺序**：流号按各自奇偶序列连续分配，拒绝的编号也不复用。开流方可在 `OPEN_ACK` 前发送 `DATA` 或 `FIN`，接收方须先确认再发回数据或 `FIN`。活动流上重复确认、重复 `FIN`、同方向 `FIN` 后继续发送数据均为连接级协议错误。
- **排空边界**：收到的 `GOAWAY.lastPeerStreamId` 必须为 0 或本端已发出的流号，多次通知只允许保持或降低。尚未发出的开流请求与超出边界的本地流按 `REFUSED_STREAM` 结束。
- **排空时限**：关闭连接时，在途流最多再运行 **30 秒**。端到端会话因路线被替换而退役时不限时，在途流运行到各自结束。
- **排空后释放底层通道**：端到端会话的流全部结束后，先结束底层通道的发送方向，保证对端读完最后的回执记录：`relay` 流发 `FIN`，不得用 `RST` 代替；WebRTC 关闭 DataChannel，不得直接关闭 `PeerConnection`。对端也结束后释放底层通道，最多等待 **30 秒**。Server 发起的会话只有一条流，收到对端的最终回执后直接关闭底层通道。
- **只有 `FIN` 表示数据完整**：连接中断时，未收到对端 `FIN` 的流以错误结束，不得当作已读完。
- **可安全重开的精确边界**：只有收到 `REFUSED_STREAM`、`TOO_MANY_STREAMS`，或者流编号大于 `GOAWAY.lastPeerStreamId` 时，才能确定对端从未处理、允许重新开流；其他任何中断必须按业务回执对账，绝不由 Mux 自动重放。
- **并发与格式守卫**：对端未关闭并发流上限 **128**（超限仅回 `RST(TOO_MANY_STREAMS)`，不关连接），待发控制帧队列上限 **1024**。已关闭流上迟到的 `DATA` 仍计入并归还连接窗口，优先级 2 同时计入并归还批量额度。违反帧格式、标志位或编号规则一律触发连接级 `PROTOCOL_ERROR`。

## 流控与调度

- **三层信用窗口（仅计算 `DATA` 载荷）**：防止单条大流占满内存，也防止批量下载饿死控制流：
  - 单流初始窗口：**256 KiB**（应用消费后归还）；
  - 整条连接初始窗口：**1 MiB**（收到并处理数据后归还，不等待应用读取）；
  - 批量共享额度（全部优先级 2 流共享）：**256 KiB**（接收端以 `streamId=0, flags=0x01` 同步归还连接与批量窗）；
  - 窗口硬上限 `2³¹−1`，超窗或溢出触发 `FLOW_CONTROL_ERROR`。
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

Java、Go 与 TypeScript 共享以下 Golden 夹具。Java 与 Go、TypeScript 与 Go 的互通测试另需设置 `MUX_INTEROP_PEER` 指向 Go 测试程序的绝对路径；未设置时跳过相应互通用例。互通用例覆盖流控、慢消费、`GOAWAY` 排空与 `relay` 嵌套。

- [`frames.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/frames.json)：合法帧逐字节一致与非法帧连接级错误判定；
- [`noise-ik-cacophony.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-ik-cacophony.json)：标准 Noise IK 握手与传输向量；
- [`noise-kk-profile.json`](../server/mux/src/test/resources/fun/fengwk/kkstudio/mux/golden/noise-kk-profile.json)：`kk-studio-mux/1` prologue 与确定性密文向量。

---

上级：[系统设计](system-design.md)
