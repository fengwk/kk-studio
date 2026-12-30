# 连接与能力架构

浏览器（Client）和执行环境（Environment）上的 Daemon 分别主动连接 Server。Server 决定谁可以访问哪台主机、使用哪项能力，Daemon 在主机上执行。即使浏览器与 Daemon 已经直连，授权、信令和能力协商仍经过 Server。

受管 IDE 可用时，浏览器从 Server 获取静态资源，Server 向 Daemon 请求动态页面，编辑器和终端的实时数据才走浏览器与 Daemon 之间的对等通道。五类长连接都使用 [Mux 线协议](mux.md)，按需在连接上开逻辑流，不必为每项能力重新握手。

## 1. 用户视角与运行表现

| 场景 | 实际表现 |
| --- | --- |
| 浏览器首次与 Daemon 传文件或建立 IDE 实时通道 | 先通过 Server 中继（Relay），策略允许时再尝试 WebRTC 直连（P2P）。成功后新流优先直连，直连断开后新流回退中继 |
| 环境卡片与传输进度 | 环境卡片显示当前标签页到该 Daemon 的新流路线（`Idle` / `Connecting` / `P2P` / `Relay`）；附件进度显示本次实际路线 |
| 授权暂时无法续期 | 控制连接和直连仍存活时，已有 P2P 流可在剩余租期内继续。**10 分钟**是单次租期，Daemon 控制连接断开会清空授权并关闭对等会话 |
| 共享环境安全开关 | 默认允许 P2P；所有者开启 `relayOnly` 后，Server 拒绝非所有者的新直连申请 |
| 能力缺失或版本不匹配 | 仅停用该项能力并提示升级，其余已启用能力不受影响 |
| 升级与离线删除 | 一键升级失败自动回滚；删除环境仅允许离线态（在线返回 `409 ENVIRONMENT_ONLINE`） |

## 2. 三层结构与四套独立版本边界

```mermaid
---
title: Daemon 三层结构
---
flowchart TD
  subgraph Daemon["Environment Daemon"]
    Caps["能力层<br>fs · exec · lsp · mcp<br>file · local-agent · ide"]
    Host["能力框架<br>capabilities 流 · 协商<br>路由 · 配置"]
    Base["基础层<br>Mux · control 流<br>心跳 · Grant · 升级"]
    Caps --> Host
    Host --> Base
  end
  CS["code-server（127.0.0.1）"]
  Caps <--> CS
```

- **职责分离**：Server 负责决策（启用哪项能力、签发哪条授权、升级到哪个版本），Daemon 负责按本机单调时钟执行；Mux 只负责帧定界、流控与关闭，上层按流类型与授权裁决是否受理开流。
- **四套互不耦合的版本边界**：
  1. **控制协议版本**：当前固定 `2`，不匹配在注册阶段直接拒绝；Mux 帧版本 `1` 和 Noise prologue `kk-studio-mux/1` 不随之变化；
  2. **能力契约版本**：每项能力独立维护整数版本（见 [`capability-versions.json`](../server/platform/daemon-server/src/main/protocol/capability-versions.json)），仅同名同版本且满足附加条件（如 `ide` 的 `runtime_build` 必须匹配 Server 的 `codeServerVersion`）才启用；
  3. **Daemon 发行版本**：仅用于展示与选择升级目标，不参与协议裁决；
  4. **Studio 构建版本**：浏览器连 `/ws/client?build=<version>` 不符时以 `4000 STUDIO_VERSION_CHANGED` 关闭并提示刷新；多节点集群要求所有 Server 节点版本一致。

## 3. 五类长连接、中继防环与 P2P 路线

```mermaid
---
title: 五类长连接拓扑
---
flowchart TD
  Client["Client"]:::info
  subgraph Cluster["Server 集群"]
    direction LR
    NA["Server A"] <-->|"/ws/cluster"| NB["Server B"]
  end
  subgraph Envs["Environment"]
    direction LR
    DX["Env X"] <-.->|"P2P / 中继"| DY["Env Y"]
  end
  Client <-->|"/ws/client"| Cluster
  Cluster <-->|"/ws/daemon"| Envs
  Client <-.->|"P2P / 中继"| Envs
```

| 连接 | 传输与加密 | 准入条件 | 建连时机 | 空闲释放 |
| --- | --- | --- | --- | --- |
| Client ↔ Server | `/ws/client` WS（明文 Mux，HTTPS 部署使用外层 TLS） | 登录 Cookie + 精确 Origin + 版本一致 | 会话打开 | 常驻 |
| Environment ↔ Server | `/ws/daemon` WS + Noise IK | [`Register`](../server/platform/daemon-server/src/main/protocol/control.proto)（`environment_id`、`daemon_instance_id`、`token`、`protocol_version=2`） | Daemon 启动 | 常驻 |
| Client ↔ Environment | 中继覆盖层或 WebRTC + Noise IK | 客户端公钥持有有效 connection grant | 首次按需 | 60 秒 |
| Environment ↔ Environment | 中继覆盖层或 WebRTC + Noise IK | 发起方公钥持有有效 connection grant | 首次按需 | 60 秒 |
| Server ↔ Server | `/ws/cluster` WS（强制内部 TLS，明文 Mux） | 集群 HMAC + 同版本 | 首次按需 | 60 秒 |

**跨节点中继示例**：浏览器接入节点 A，目标 Daemon 注册在节点 B。A 经 `/ws/cluster` 把中继流交给 B，B 再接到本机持有的 Daemon 连接。两节点只转发内层加密字节。若直连成功，新对等流的数据不绕经 A 和 B，双方到 Server 的连接仍保留。

- **中继准入**：目标环境的连接所在节点（Owner）在向 Daemon 开流前和确认后都检查 READY 实例、环境和连接授权。有来源公钥时须匹配该公钥，携带用户身份时还要匹配授权用户；只有来源用户时按用户匹配。撤权后若无匹配授权，关闭对应中继。中继通过不代表获准打开内层业务流。
- **P2P 信令**：目标 Owner 对 offer 复用中继准入检查，并按操作者检查目标和可选来源环境的 `relayOnly`。拒绝不合规的申请，不因已发 STUN 参数而放行。`signalId` 为规范 UUID，待处理的重复 offer 被拒；SDP 上限 16 KiB，信令等待 30 秒，节点间信令 RPC 超时 10 秒。
- **连接复用、并发建连与重连退避**：
  - 每对端点选一条路线发起新流；相向并发建连且同路线时保留标识较小方（Daemon 公钥按字节序、节点 UUID 按字典序）：对等 Mux 会话的落选连接发 `GOAWAY` 优雅排空，集群 `/ws/cluster` 的落选升级请求返回 **409**。
  - 端到端意外断连按 **250 ms 起、翻倍至 10 秒、±20% 抖动**退避重连。浏览器中继建连超时 **15 秒**、P2P 建连超时 **10 秒**，流控与 `8:4:1` 调度见 [Mux 流控与调度](mux.md#流控与调度)。
- **中继防环五条硬规则**：
  1. `relay` 流只允许开在含 Server 一端的直接连接上，中继覆盖层与 P2P 内禁开 `relay`；
  2. Daemon 只作终点，绝不替第三方转发；
  3. 节点从 `/ws/cluster` 收到的 `relay` / `ide-http` / `rpc` 只在本机消费或接本机 `READY` Daemon，绝不转出（最长 2 跳：`发起方 → 节点 A → 节点 B → Daemon`）；
  4. 授权、信令与连接申请均走控制流，不走中继覆盖层；
  5. 每一跳独立流控，不阻塞同连接上的其他流。

```mermaid
---
title: 端到端路线状态
---
stateDiagram-v2
  [*] --> Idle
  Idle --> Connecting : 开流
  Connecting --> Relay : 中继就绪
  Connecting --> Idle : 无流
  Relay --> P2P : WebRTC 就绪
  P2P --> Connecting : 断开 / 仅中继
  Relay --> Connecting : 断开重连
  Relay --> Idle : 空闲 60s
  P2P --> Idle : 空闲 60s
```

- **先中继后 P2P 切换细节**：
  - 状态图描述对等数据路线。浏览器与 Daemon 之间适用于 `file`、`ide-data`，跨环境适用于 `file`、`exec`。Daemon 可复用已有对等会话；没有可用会话时先建立中继，在仍有需求且获得 P2P 参数时尝试直连。Server 按每次跨环境操作检查源、目标环境对操作者的 `relayOnly` 限制。
  - 当次 `PeerTarget` 没有 P2P 参数时，Daemon 只能走中继。同一对端只要还有一个仅中继的操作租用连接，所有新流共用中继，入站直连和已取消的升级结果都不能替换它。最后一个受限操作释放连接后，仍有需求时可按最新获准的 P2P 参数升级。
  - 文件复制在开流时重新选路也须遵守当次许可。只有未发出 `OPEN` 时才可改用替代会话；已发出后不重放。
  - 每条对等连接同时至多进行一次 P2P 升级。浏览器首次有直连参数时默认等 30 秒，从不允许变为允许时可立即尝试；Daemon 首次符合条件即可尝试。失败保留中继，有需求时按 30 秒起、逐次翻倍至 5 分钟的间隔重试，Daemon 另加 ±20% 抖动。
  - `P2pNetwork` 的 `stun_urls` 来自系统设置 `mux.stunUrls`（最多 16 项，按输入顺序去重），`daemon_udp_port` 来自 `mux.daemonUdpPort`（0 表示随机，1–65535 由 Daemon 的直连共用）。候选随 SDP 一次发送。浏览器 ICE 收集窗 **1 秒**（尚无候选则续等到完成或超时，不发空候选），DataChannel 固定标签 `kk-studio-mux`（`ordered: true`）。
  - 首次进入 `Relay` **不关闭任何在途流**。稳定路线在 `Relay ↔ P2P` 切换时，浏览器关闭旧路线 `ide-data` 流并由工作台凭 `reconnectionToken` 尝试重连。旧路线仍可用时，在途 `file` / `exec` 留在原会话执行至结束；路线已断时须按业务回执判断结果。浏览器开流时收到不含直连参数的目标信息，才会据此向原 P2P 会话发 `GOAWAY` 并改用中继。

## 4. 注册、心跳与受管升级

- **注册就绪**：Daemon 连 `/ws/daemon` 完成 Noise IK 握手并在 `AUTH` 发 `REGISTER` → Server 回 `AUTH_ACK(RegisterAck)` → Daemon 核对部署后开 `control` 流 → Server 下发基础配置 `ENVIRONMENT_CONFIG` → Daemon 上报 `READY`。
- **注册与路由身份**：`Register.environment_id`、`RelayOpen.environment_id` 及存在时的 `Envelope.environment_id` 在 Protobuf 中为正 `int64`，浏览器和 HTTP 中的业务 ID 使用规范正十进制字符串，不作为浮点数解析。`RegisterAck` 必须包含规范 UUID `route_generation` 与 `deployment_id`；后者来自 `system_identity.deployment_id`，用于隔离不同部署的同号对象，不是凭据。Daemon 拒绝含未知字段的确认，也拒绝与绑定卡片部署不一致的确认。`daemon_instance_id` 是进程 UUID，`route_generation` 是连接代次 UUID；注册凭据与 Noise 握手确认的公钥不由这些 ID 替代。
- **控制连接重建**：普通连接故障默认从 **1 秒**开始退避，逐次翻倍至 **30 秒**，已发过 `READY` 的连接断开后重置退避。优雅 `GOAWAY` 或需切换连接的配置变化触发立即重连。注册被拒则停止重连。新连接重新注册并协商能力，旧授权表不沿用。
- **双层心跳**：Mux 层连续 **15 秒**无帧发 `PING`、**45 秒**无收帧断连；应用层 Daemon 每 **15 秒**在 `control` 流发 `HEARTBEAT`。
- **一键在线升级**：Daemon 下载官方脚本交由独立 OS 任务备份替换重启；新版本须在 **2 分钟内 READY** 且后续 **60 秒持续在线无重启**才算成功，否则自动回滚。存在在途调用或活动 IDE 视图时拒绝启动升级。

## 5. PDP / PEP 授权（Grant）

Server（PDP 策略决策点）集中裁决并下发授权，Daemon（PEP 策略执行点）查本机单调时钟授权表直接放行，开流时不回查 Server、不受系统墙钟跳变影响：

```mermaid
---
title: Grant 授权时序
---
sequenceDiagram
  participant B as Client / Environment
  participant S as Server
  participant D as 目标 Environment
  B->>S: 申请授权
  S->>D: GrantUpdate
  D-->>S: GrantAck
  S-->>B: 目标公钥 · P2P 参数
  B->>D: Noise IK + AUTH
  B->>D: OPEN file / exec / ide-data
  D-->>B: OPEN_ACK
  loop 每 60s 续期
    S->>D: GrantUpdate
    D-->>S: GrantAck
  end
  alt 撤销
    S->>D: GrantUpdate(revoke)
    D-->>B: 中止流 / 关连接
  end
```

- **授权键与租约**：键为 `(subject_key, stream_type, reference)`（连接授权后两项为空；`file`/`exec` 的 `reference` 为操作引用：已登记的跨环境复制或执行使用规范正十进制操作 ID，Temp 与技能文件操作使用请求 UUID；`ide-data` 使用视图 UUID 并绑定 `binding_epoch`）。`subject_key` 为 Noise 握手确认的 32 字节 X25519 静态公钥。`GrantUpdate.sequence` 在每条控制连接内从正数严格递增，Daemon 按序应用再回同序号 ACK，**10 秒**未收到 ACK 即判本次请求不可用。
- **更新与到期**：同键更新替换授权范围，从 Daemon 应用时起计 **10 分钟**，未列出的键保留原期限。流授权撤销或过期会重置对应流；连接授权撤销或过期会关闭对应主体的对等连接。Server 每 **60 秒**安排续期，新连接协商 `Applied` 后重发该实例仍有效的授权。
- **未确认授权的撤销**：撤销同样作用于已发送、尚未收到 ACK 的新增授权，撤销帧排在新增帧之后，该授权收到 ACK 后不保留、不续期。账号停用与执行结束在新增授权收到 ACK 后补发撤销。
- **续期与撤权检查**：只为仍有持有者且没有待处理变更的流授权续期，并续期这些主体的连接授权。停止续期不等于立即撤销。
  - **IDE 视图**：按事件连接上的已绑定使用证明和原授权范围复核，见 [IDE 会话与在途复核](server/ide/spec.md)；
  - **浏览器登录态**：下发前与 ACK 后均复核主库有效登录会话，订阅登出通知实时撤权；
  - **浏览器文件活性**：客户端每 **60 秒**及重连后重报 `file-grant`，超 **125 秒**未续报停止续期（上传待登记票据保留 10 分钟）；
  - **执行期跨环境授权**：下发前和收到 ACK 后均检查发起执行和本次操作的授权。等待 ACK 期间若只有额外端点失权，Server 撤销本次操作的流授权，不返回可用目标，也不结束仍有资格的发起执行。Server 每 **15 秒**复核，并在收到空间权限事件时提前复核。最后一条流授权撤销时同步撤销连接授权，环境删除立即触发全量清理。

## 6. 能力协商与契约版本

- **协商流程**：Server 收到 `READY` 后在管理连接打开 `capabilities` 流 → Daemon 上报本机能力与整数版本 → Server 按自身实现核对并回发 `CapabilitySelection` 启用清单 → Daemon 回复 `CapabilitySelectionApplied` → Server 持久化启用集合、下发 `CAPABILITY_CONFIG` 并重发有效 Grant。
- **基础与能力配置分离**：`control` 流的 `ENVIRONMENT_CONFIG` 下发带 `version` 的完整配置快照，`config` 包含可选的 `proxy_url` 与 `bash_executable`（本地缓存）。`capabilities` 流向已启用的 `mcp` 和 `local-agent` 独立发送 `CAPABILITY_CONFIG`，Daemon 回 `CAPABILITY_CONFIG_RESULT`（`capability`、`version`、`code`、`field`）；单项失败不发布该项新配置，不影响其他能力。`lsp` 只参与启用协商，目录、安装和查询均由本机 Daemon 处理，不下发 LSP 配置或转发查询。
- **17 项能力与 8 份协议源**：[`capability-versions.json`](../server/platform/daemon-server/src/main/protocol/capability-versions.json) 是版本与源文件摘要清单。契约变更须递增对应版本并运行 [`scripts/dev/verify/generated-contracts/write.sh`](../scripts/dev/verify/generated-contracts/write.sh) 同步生成物。未启用的协议流以 `RST(REFUSED_STREAM)` 拒绝，缺授权以 `RST(UNAUTHORIZED)` 拒绝。

| 版本 | 能力 |
| --- | --- |
| 4 | `fs.read`、`fs.write`、`fs.write.preview`、`fs.edit`、`fs.edit.preview`、`fs.find-files`、`fs.grep`、`process.exec`、`host.directories`、`host.workspace`、`mcp` |
| 5 | `agent.context`、`exec`、`file`、`lsp` |
| 6 | `ide` |
| 8 | `local-agent` |

## 7. 全仓 10 类逻辑流注册表

控制、能力与 `agent-turn` 等 Daemon 协议流，以及 `events`、`rpc`，采用 4 字节大端无符号长度前缀分界。Daemon 协议与 `agent-turn` 的单条消息上限 **16 MiB**，编码为 Protobuf。`events` 编码为 JSON：Server 发往浏览器的单帧正文预算为 `min(applicationEventMaxBytes, 16 MiB)`（默认 **2 MiB**），浏览器接收解码硬上限为 **16 MiB**。浏览器发往 Server 的单帧正文上限为 **2,097,148 字节**（含 4 字节前缀总长不超过 **2 MiB**）。`rpc` 按过程各自限额；`relay` 内层加密字节、`ide-data` 原始字节等按各自协议传输：

| 流名 | 归属层 | 方向（开流 → 接收） | 级别 | 关键开流参数与载荷 |
| --- | --- | --- | --- | --- |
| `control` | 基础层 | Daemon → Server | `0` | 身份取自 `REGISTER`；传输状态、基础配置、升级、Grant 与 P2P 信令 |
| `events` | 基础层 | Client → Server | `1` | 订阅、快照、增量、授权申请、P2P 信令与 IDE 使用证明 |
| `relay` | 基础层 | 发起方 → Server / 下一跳 | `1` | 发起方用 `RelayOpen` 指定目标环境与实例 ID，Server 向目标 Daemon 开流时参数为空；原样传输内层 Noise 加密字节（实例不符回 `TARGET_CHANGED`） |
| `rpc` | 基础层 | Server → Server | `1` | ASCII 过程名；单次有界 JSON 请求与响应 |
| `capabilities` | 能力框架 | Server → Daemon | `0` | 能力清单协商、配置下发、原子能力调用、`EXECUTION_CALL`、资源上传、Temp 发布、操作回执查询与 IDE/Local 控制 |
| `agent-turn` | `local-agent` | Server → Daemon | `1` | 正 `int64` 的本地运行和执行 ID、流代次 UUID 与游标；回报原生事件流并接收游标 ACK |
| `ide-http` | `ide` | Server → Daemon（可跨一跳） | `1` | `IdeStreamOpen` 绑定视图和代次；文档请求附网关校验的 `static_base` 与 `studio_origin`。`content_length` 缺省表示长度未知，以 `FIN` 定界；零表示无请求体。空 `OPEN_ACK` 不是 HTTP 响应 |
| `ide-data` | `ide` | Client → Daemon | `1` | `EndToEndOpen` 指定视图和绑定代次，`params` 为 [`IdeDataOpen`](../server/platform/daemon-server/src/main/protocol/ide.proto)（`reconnection_token`、`reconnect`）；双向 VS Code 原始协议字节 |
| `file` | `file` | Client / Server / Daemon → Daemon | `2` | `EndToEndOpen.reference` 为操作引用；按 `FileStreamGrant` 上传、读取、查询状态、跨环境复制或同步技能 |
| `exec` | `exec` | Daemon → Daemon | `2` | `EndToEndOpen.reference` 为操作 ID；双向续租、标准输出/错误与退出结果 |

## 8. IDE 能力与多节点集群要点

- **IDE 三路分离**：`ide` 能力仅在契约版本（6）与 `codeServerVersion`（当前 `4.151.0-kk.1`，见 [`environment/runtime-manifest.json`](../environment/runtime-manifest.json)）均与 Server 内置静态资源匹配时启用。VS Code 核心静态文件由独立 IDE Origin 从 Server 本地 `ide-static/` 长期缓存直出，入口页与宿主动态接口经 `ide-http` 转发，编辑器与终端等工作台实时数据经 `ide-data` 端到端传输；这与 Agent 本机 LSP 查询是两条不同路径。共享文档通过受管内核的管理 IPC 转交给 Daemon，不增加独立的 Mux 流；工作台是否可用取决于配套的受管构建。
- **多节点集群互联**：节点间按需经 `/ws/cluster`（强制内部 TLS（HTTPS/WSS 证书校验）+ HMAC 防重放，无 Noise）建立单条复用连接，校验双方构建版本完全一致，空闲 **60 秒**自动关闭，仅传输 `rpc`、`relay` 与 `ide-http` 三类流；滚动升级前须确认版本一致或停齐旧节点再起新节点。

---

上级：[系统设计](system-design.md)
