# Daemon 分层、统一连接与 IDE 重构方案

**浏览器、Studio 节点和 Daemon 之间的五类双向长连接统一使用 Mux。同一对端点复用连接，不为每项能力单独建连。** 例如，Daemon 注册就绪后，Studio 在原连接上打开 `capabilities` 流，决定可以使用哪些能力；直到用户传文件或打开 IDE，才需要浏览器到 Daemon 的连接。

本文描述目标架构：只定义一套注册、管理和能力协议，不依赖某个已发布版本。Daemon 的基座、能力基座和各项能力由胶水代码装配。Studio 决定授权，Daemon 按租约执行；Studio 提供 IDE 核心静态资源，浏览器经端到端连接收发 IDE 数据。实现时同步更新[整体架构 §8](architecture-refactor.md#8-通信)、[Mux 线协议](modules/mux.md)、[IDE](modules/ide.md)和[Environment Daemon 安装与运行](operations/environment-daemon.md)。

## 1. 用户看到的变化

| 场景 | 结果 |
| --- | --- |
| 第一次传文件或打开 IDE | 立即经中继可用；后台打洞成功后自动改走 P2P，P2P 断开后自动回到中继 |
| 环境卡片 | 一行“连接 · 空闲／连接中／P2P／中继”，表示本标签页到该 Daemon 的连接 |
| 文件传输与 IDE | 附件进度和 IDE 窗格各自显示所在路线 |
| Studio 短暂不可达 | 已经走 P2P 的传输和 IDE 继续工作 |
| 打开多个 IDE 窗口 | 工作台资源只下载一次，所有环境共用浏览器缓存 |
| 局域网 `http://<IP>` 部署 | 工作台、文件和 IDE 可用；Webview 与剪贴板读取需要 https 或 localhost |
| IDE 端口预览 | 不提供 |
| 共享环境 | 默认允许 P2P；所有者可设为仅中继，其他成员的连接只走中继 |
| 已注册的环境缺少某项能力，或能力契约不匹配 | 只停用该项，使用时说明原因；其他已启用的能力照常工作 |
| 升级 Daemon | 环境所有者在 Studio 点一次；新版本不稳定时自动回到旧版本 |

## 2. 架构

```mermaid
flowchart TB
    subgraph Daemon["Daemon 进程 · 入口胶水代码装配三层"]
        Caps["能力 · 各带契约版本<br/>工具、file、exec<br/>local-agent、ide"]
        Host["能力基座<br/>capabilities：协商与配置<br/>业务流路由、工具调用"]
        Base["基座 · 注册与就绪<br/>Mux：连接与流实例<br/>control：心跳、授权、升级"]
        Caps -->|"依赖"| Host
        Host -->|"依赖"| Base
    end
    CS["code-server 进程<br/>code-server 桥"]
    Caps <-->|"仅 ide，经本机接口"| CS
```

Daemon 自下而上分为基座、能力基座和能力三层，由胶水代码装配；code-server 是 ide 能力管理的外部进程。Studio 与浏览器按同样的层次组织。

### 2.1 各层定义

- **基座（foundation）**：让 Daemon 能被 Studio 托管的最小集合——能连接、能注册、能报告存活与状态、能执行授权、能被升级。
  - 组成：Mux 连接（§3）、注册与心跳（§4.1、§4.2）、授权（§5）、升级（§4.3）。
  - 规则：不识别业务能力。没有启用任何能力时，只要管理连接可用，基座仍能上报状态、执行升级。
- **能力基座（capability host）**：能力的运行框架。它规定能力怎样接入，不规定能力做什么。
  - 组成：能力登记、与 Studio 的能力协商、流与消息的路由、工具调用的生命周期、能力配置的下发（§6）。
  - 规则：用同一份清单描述所有能力；新增能力不需要修改注册消息。
- **能力（capability）**：可独立启用、独立演进的功能单元，以名称和整数版本标识；版本覆盖它的全部消息、流类型、配置和语义。
  - 例子：每个工具各算一项（`fs.read`、`fs.grep` 等）、`file`（附件与 `env cp`）、`exec`（`env exec`）、`local-agent`、`ide`、`lsp`、`mcp`。
  - 规则：只依赖能力基座和基座；协议或语义改变必须升版本（§6.3）。
- **胶水代码（composition root）**：进程入口处唯一的装配代码。它创建基座和能力基座，实例化各能力、注入依赖并登记到能力基座；它是唯一知道全部具体实现的地方，自身不含业务规则。
- **code-server 桥**：code-server 进程内由 kk 提供的受管接口，是 ide 能力与 code-server 之间唯一的边界（§8.2）。

### 2.2 依赖规则

1. **上层只依赖下层**：能力 → 能力基座 → 基座。
2. **能力之间互不依赖。** 需要协作时，由胶水代码把一方的窄接口注入另一方，例如写文件后通知 IDE 刷新资源管理器；对方能力未启用时，这个接口什么也不做。
3. **Mux 管流实例，上层定义流类型。** Mux 分配流编号、按编号收发数据、执行流控和关闭。收到 `OPEN` 时，上层根据类型和授权决定是否受理：`control`、`relay` 属于基座，`capabilities` 属于能力基座，`file`、`ide-data` 等由所属能力处理（§7）。Mux 不解释开流参数和业务结果。
4. **Studio 决定，Daemon 执行。** 启用哪些能力、谁能连接和开流、升级到哪个版本，都由 Studio 决定。浏览器只有 Mux 连接和使用能力的客户端代码。

### 2.3 演进规则

- **只实现一套控制协议。** 注册时核对当前协议标识，不匹配就拒绝注册，不进入在线状态，也不能通过这条连接升级。控制协议标识独立于 Daemon 发行版本号。
- **能力各带一个整数版本。** Studio 每项能力只实现一个版本，只启用同名同版本且满足该能力附带条件的项（§6）。
- **Daemon 版本号不参与判断**，只用于显示和选择升级目标。
- **其余连接不重复能力协商。** 浏览器的代码随 Studio 下发：连接 `/ws/client` 时核对前端构建版本，不同则拒绝并提示刷新，所以浏览器总与 Studio 同版本。Studio 节点之间只接受同版本（§9）。浏览器与 Daemon、Daemon 与 Daemon 之间只使用 Studio 为双方都启用的能力（§6.3）。

## 3. Mux 连接

### 3.1 协议分层

下图取同一标签页到同一 Daemon 的两个文件上传和一条 IDE 数据流：**两种流类型、三条流实例、一条端到端 Mux 连接。** 上层按需开流，通过读写器收发数据；Mux 把各条流的数据复用到同一承载上。

```mermaid
flowchart TB
    subgraph Upper["上层 · 定义流类型、开流参数和业务结果"]
        A["文件上传 A<br/>file · 操作 A"]
        B["文件上传 B<br/>file · 操作 B"]
        I["IDE 数据<br/>ide-data · 视图与绑定代次"]
    end
    A -->|"字节与消息读写器"| SA["Mux 流 1"]
    B -->|"字节与消息读写器"| SB["Mux 流 3"]
    I -->|"字节读写器"| SI["Mux 流 5"]
    SA --> C["一条端到端 Mux 连接<br/>按编号分发 · 流控与调度"]
    SB --> C
    SI --> C
    C --> N["加密 · Noise IK"] --> K["承载 · 中继或 WebRTC"]
```

编号在连接内分配，与流类型无关。Daemon 在同一条连接的另一端按编号还原各条流；上传是否成功由文件回执决定，不由 Mux 的关闭帧决定。Daemon ↔ Studio 是另一对端点，它的 `control` 与 `capabilities` 也按同样方式复用（§6.1）。

自下而上：

- **承载（carrier）**：为一条连接提供可靠、有序、双向的字节流，可以是 WebSocket（跑在 TCP 上）、WebRTC DataChannel（跑在 SCTP 上），或另一条连接里的 `relay` 流（§3.5）。拥塞控制由承载负责：TCP 与 SCTP 已经按网络状况调节发送速度，连接层再加一套，两套会对同一次拥堵各自降速。换承载不改上层。浏览器的 fetch 只能先发完请求再处理响应，没有双向流，不作承载。
- **加密（secure channel）**：位于连接层最底部。有 Daemon 一端的连接都用 Noise IK：握手时双方证明各自的静态公钥，之后每条记录是一个完整帧的密文，帧头也在其中，所以中继节点只搬运密文。浏览器 ↔ Studio 依靠部署的 https：页面脚本本身就经这条通道下载，再加一层加密不会更安全。Studio ↔ Studio 依靠强制的节点间 TLS。
- **连接（connection）**：两个端点之间的一条多路复用会话，负责组帧、流控、公平调度（§3.4）、存活检测（§4.2），以及流的打开、半关闭与中止。它只把字节可靠、公平地送到，不认识业务数据。
- **流（stream）**：连接内一条独立流控的双向字节序列。`OPEN` 带三样东西：类型决定接收方交给哪个处理者，作用类似端口号；级别决定调度份额；开流参数是业务引用，接收方据此核对授权（§5）。受理后回 `OPEN_ACK`，否则以 `RST` 拒绝。
- **读写器（codec）**：业务读写流的唯一方式。消息读写器只负责分界，每条消息是 4 字节大端长度加内容，上限由流类型规定；字节读写器直接读写原始字节。同一条流可以先读写消息、再读写字节，两个方向也可以不同，例如上传时一个方向是文件字节，另一个方向是一条回执消息。三端各实现一次，各流类型不再自己处理分界。

另有两条约定：

- **一种编码。** 与 Daemon 有关的流，开流参数和消息都用 protobuf，一条流上的多种数据结构用 `oneof` 区分。浏览器 ↔ Studio 的 `events` 流用 JSON，与 HTTP 接口共用生成的类型。
- **三端共用线格式。** 记录、帧、Noise profile、流编号和错误码由 [Mux 线协议](modules/mux.md) 统一定义；浏览器、Studio、Daemon 用同一组 golden 夹具逐字节验证实现。

### 3.2 五类连接

```mermaid
flowchart TB
    Browser["浏览器标签页"]
    subgraph Cluster["Studio 集群"]
        NA["Studio 节点 A"]
        NB["Studio 节点 B"]
    end
    DX["Daemon X"]
    DY["Daemon Y"]

    Browser ===|"/ws/client<br/>https 部署时 TLS"| NA
    NA ===|"节点间 · TLS"| NB
    DX ===|"/ws/daemon · Noise"| NA
    DY ===|"/ws/daemon · Noise"| NB
    Browser ===|"P2P · Noise"| DX
    Browser -.-|"中继 · Noise 端到端"| DY
    DX -.-|"中继 · Noise 端到端"| DY
```

图中是可能的通信关系，不是启动时要建立的全连接网络。实线是直接连接，虚线是经中继的 overlay 连接（§3.5）。浏览器 ↔ Daemon 与 Daemon ↔ Daemon 合称端到端连接：二者都可以走 P2P 或中继，加密在两个端点之间，中继只转接字节。

这里统一的是**应用节点之间的双向长连接**。页面、REST 和 IDE 资源仍可走 HTTP 短请求；[对象存储的预签名 PUT](modules/platform.md)、升级包下载、ICE 使用的 STUN，以及 Daemon 到本机 code-server 的接口（§8.2），都不属于这五类连接。

| 连接 | 承载 | 准入条件 | 建立 | 空闲释放 |
| --- | --- | --- | --- | --- |
| 浏览器 ↔ Studio | `/ws/client` WebSocket，https 部署时为 TLS，不加 Noise | 登录 Cookie 与同源，前端版本相同 | 页面加载时 | 不释放 |
| Daemon ↔ Studio | `/ws/daemon` WebSocket，Noise IK | `REGISTER` | Daemon 启动时 | 不释放 |
| 浏览器 ↔ Daemon | 中继或 WebRTC，Noise IK | 标签页公钥持有连接授权（§5） | 首次需要时 | 60 秒 |
| Daemon ↔ Daemon | 中继或 WebRTC，Noise IK | 发起方公钥持有连接授权 | 首次需要时 | 60 秒 |
| Studio ↔ Studio | 内部 WebSocket，强制 TLS，不加 Noise | 集群 HMAC，版本相同 | 首次需要时 | 60 秒 |

- **每对端点复用一条接收新流的连接。** 端点按浏览器标签页、Studio 节点或 Daemon 实例识别，不按 IP 或业务类型识别；IDE iframe 使用所在标签页的连接。同一端并发的首次使用共享一次建连。Mux 两端都能开流，反向请求不需要反向拨号，仍须按该方向授权（§5）。
- **同时建连与切换路线。** 两个 Daemon 或两个节点相向建连，双方认证成功且路线相同后，保留标识较小一方（Daemon 公钥按字节、节点 ID 按规范字符串排序）发起的连接。中继与 P2P 重叠则按 §3.3 选择 P2P。未选中的连接停止接收新流，已受理的流结束后关闭；这不等于把同一份数据在两条路线上各发一次。
- **空闲释放与重连。** 只有浏览器 ↔ Studio、Daemon ↔ Studio 两条控制路径常驻，在标签页仍登录或 Daemon 服务仍运行时退避重连。其余三类连接最后一条流关闭 60 秒后发 `GOAWAY` 并关闭；连接级 `PING` 不重置这个计时。意外断开时，仅在有业务需要时重建；端到端连接按 250 毫秒起、最长 10 秒、±20% 抖动的退避重连。
- **流不迁移。** 连接断开时其中的流随之关闭，业务按各自的回执恢复：文件与跨环境命令按操作 ID 查询结果，文件未完成时重新传输；IDE 由 VS Code 断线续接（§8.5）。

### 3.3 路线：先中继，再 P2P

```mermaid
stateDiagram-v2
    direction LR
    state "空闲" as Idle
    state "连接中" as Connecting
    state "中继" as Relay
    state "P2P" as Direct
    [*] --> Idle
    Idle --> Connecting: 需要连接
    Connecting --> Relay: 中继建好
    Connecting --> Idle: 不再需要
    Relay --> Direct: 打洞成功
    Relay --> Connecting: 断开，仍需要
    Direct --> Connecting: 断开，仍需要
    Relay --> Idle: 空闲 60 秒或断开
    Direct --> Idle: 空闲 60 秒或断开
```

1. 首次需要时，发起方向 Studio 申请连接并附上自己的公钥。Studio 为它新增连接授权（§5），收到 Daemon 确认后回复可以连接，并给出 Daemon 的公钥。发起方在自己到 Studio 的连接上打开 `relay`，经中继建连（§3.5）；建好即可开流，路线为中继。
2. Studio 告知本次授权允许 P2P 时，双方才在后台尝试 WebRTC：SDP 经 Studio 转发，ICE 候选随 SDP 一次发送。DataChannel 打通并完成 Noise IK 后，新流改走 P2P，路线变为 P2P；中继连接不再接收新流，现有流结束后关闭。打洞沿用同一个连接授权，不需要再次申请。
3. P2P 断开时，若仍有业务需要，回到连接中并重新经中继建连，建好后路线变为中继；随后按 30 秒起、最长 5 分钟的退避重新打洞。断开时没有业务需要就回到空闲。
4. 打洞失败时继续使用中继。

以同节点中继为例：浏览器和 Daemon 都已连到同一个 Studio 时，两段各开一条 `relay` 流，就可以在其中建立一条端到端 Mux 会话；不用新增 WebSocket。跨节点但节点对尚未连接时，首次转接才需建立节点间承载。改走 P2P 时，才为这对端点建立独立的 WebRTC 承载，而不是为每个文件或 IDE 窗口各建一条。

连接层报告实际路线，取值为空闲、连接中、P2P、中继（英文 `Idle`、`Connecting`、`P2P`、`Relay`）。环境就绪时，环境卡片的一行“连接 · 路线”表示本标签页新流会走的路线；附件进度和 IDE 窗格分别显示各自数据流正在走的路线。例如，新流已改走 P2P，仍在中继上传输的文件继续显示“中继”。Daemon 离线时，环境卡片只显示离线状态。

- **P2P 的网络条件。** 局域网内的 P2P 要求 Daemon 主机能收到入站 UDP。Studio 的部署配置提供 STUN 服务器和 Daemon 的 P2P UDP 端口，随打洞信令下发：STUN 可以指向局域网内的服务器；指定端口时，Daemon 的全部 P2P 连接共用这一个端口，便于在防火墙放行；不指定时随机选择。
- **仅中继。** P2P 会让两端得知对方的 IP 地址。共享环境默认允许 P2P；环境所有者可以设为“仅中继”，此时其他成员的连接只走中继，双方不为这次连接启动 ICE，Studio 也不转发打洞信令。

### 3.4 公平调度

```mermaid
flowchart TB
    P0["级别 0<br/>control、capabilities"]
    P1["级别 1<br/>events、relay、rpc<br/>agent-turn<br/>ide-http、ide-data"]
    P2["级别 2<br/>file、exec"]
    Quota["批量在途额度<br/>每条连接 256 KiB"]
    WRR["加权轮转<br/>同级按流轮转<br/>每次最多 16 KiB"]
    CF["控制帧<br/>WINDOW_UPDATE、PING<br/>FIN、RST …"]
    Queue["承载写入队列<br/>上限 256 KiB"]
    Carrier["承载<br/>TCP 或 SCTP<br/>负责拥塞控制"]
    P0 -->|"权重 8"| WRR
    P1 -->|"权重 4"| WRR
    P2 --> Quota
    Quota -->|"权重 1"| WRR
    WRR --> Queue
    CF -->|"始终先发"| Queue
    Queue --> Carrier
```

- 非 `DATA` 帧始终先发。
- `DATA` 按级别加权轮转：级别 0（控制）、1（交互）、2（批量）的权重为 8、4、1，按字节分配发送机会；某一级没有数据时，其余级别用满带宽。同一级别内按流轮转，每轮每流最多一帧（不超过 16 KiB）。
- **批量在途额度。** 一条连接上全部级别 2 的流共享 256 KiB 在途额度：已发出、尚未被对端以 `WINDOW_UPDATE` 归还的批量字节不超过这个数。在途字节就是排在承载、操作系统和网络缓冲里的字节，所以交互流的帧最多排在约 256 KiB 批量数据之后。单个文件的吞吐不受影响，因为单流窗口本来就是 256 KiB；同时传多个文件时，总吞吐与传一个文件相同。
- **承载写入队列。** 发送端交给承载、尚未写出的字节（WebSocket 与 DataChannel 的 `bufferedAmount`，Go 与 Java 的写队列）上限 256 KiB，使排队发生在调度之前。操作系统和网络里的缓冲由在途额度约束，连接层不直接控制。
- 各流有独立窗口（256 KiB），共同受连接窗口（1 MiB）与承载带宽限制。
- 中继看不到内层的流：外层 `relay` 流按交互级调度，内层连接在两个端点之间按同样规则调度，批量在途额度也由两个端点计算。

### 3.5 中继与环路

承载是 WebSocket 或 WebRTC 的连接叫直接连接。经中继的端到端连接叫 overlay 连接，它的承载是一串首尾相接的 `relay` 流：发起方在自己到 Studio 的连接上打开 `relay`，节点在下一跳再开一条，把两条流接在一起，只搬运字节，不解开内层连接。

```mermaid
flowchart TB
    Origin["发起方<br/>浏览器或 Daemon"]
    NA["Studio 节点 A"]
    NB["Studio 节点 B"]
    Target["目标 Daemon"]
    NC["Studio 节点 C"]
    Other["其他 Daemon"]

    Origin -->|"relay ①<br/>发起方到 Studio 的连接"| NA
    NA -->|"relay ②<br/>节点间连接"| NB
    NB -->|"relay ③<br/>Daemon 连接"| Target
    Origin -.-|"overlay 连接<br/>Noise 端到端<br/>节点只见密文"| Target
    NB --x|"规则 3<br/>不再转出"| NC
    Target --x|"规则 2<br/>不替别人转发"| Other
```

以下规则保证转接不会形成环路：

1. **`relay` 只开在有 Studio 一端的直接连接上**：浏览器 ↔ Studio、Daemon ↔ Studio、Studio ↔ Studio。overlay 连接和 P2P 连接里都不能再开 `relay`。嵌套因此最多一层，不会出现“甲承载乙、乙又承载甲”。
2. **只有 Studio 节点转接。** Daemon 只做终点，不替别人转发。
3. **最多跨一次节点。** 节点从节点间连接收到的流（`relay`、`ide-http`、`rpc`）只在本机处理，或接到本机持有的 Daemon 连接，不再转出。本机不持有目标时以 `RST(REFUSED_STREAM)` 拒绝，发起节点重新查询路由后最多重试一次。最长路径是发起方 → 节点 A → 节点 B → Daemon。
4. **overlay 连接只依赖直接连接。** 申请连接、打洞信令和授权消息都走 `events`、`control` 与节点间连接，从不走 overlay 连接本身，所以建连时不会互相等待。
5. **每一跳各自流控。** 下一跳的窗口用完时，节点停止读取上一跳的这条流，背压一路传回发起方；连接的读循环不会因为某一条流停下，同一连接上的其他流不受影响。

## 4. 注册、心跳与升级

### 4.1 注册与管理就绪

1. Daemon 连接 `/ws/daemon` 并完成 Noise IK。首个加密的 Mux `AUTH` 帧携带 `REGISTER`：环境 ID、实例 ID、注册凭据与控制协议标识。Studio 校验通过并登记路由后，才以 `AUTH_ACK` 返回路由代次。
2. Daemon 在已认证的连接上打开唯一的 `control` 流。Studio 下发基座配置（代理地址）；Daemon 应用配置、备好流处理器，然后发送 `READY`，报告发行版本、宿主信息与运行状态。
3. **`READY` 表示基座可管理，不表示业务已启用。** 状态、授权、打洞信令及 `UPDATE` / `UPDATE_RESULT` 由基座在 `control` 上收发。能力的清单、配置和调用由能力基座在 `capabilities` 上收发（§6）。即使启用清单为空，状态和受管升级仍可用。

### 4.2 心跳

心跳由两件独立的事组成：

- **存活检测**：每条连接 15 秒没有发出任何帧就发 `PING`，45 秒收不到任何帧即断开。它只判断连接是否还通，由连接层统一实现。
- **状态上报**：Daemon 每 15 秒在 `control` 流上发 `HEARTBEAT`，附带运行快照（Daemon 版本、更新进度、配置状态）；状态变化时另发 `RUNTIME_STATUS`。Studio 据此更新环境状态。

心跳不携带授权或能力数据。45 秒的断开阈值让短暂的网络抖动不触发重连；连接断开后，授权仍按 §5 的租约保持。

### 4.3 一键升级

```mermaid
flowchart TD
    Click["所有者点击<br/>「升级 Daemon」"]
    Job["下载目标版本安装脚本<br/>交给 OS 级独立任务"]
    Swap["备份旧程序与 Daemon 状态<br/>替换程序并启动"]
    Ready{"2 分钟内<br/>READY？"}
    Stable{"之后 60 秒<br/>持续在线？"}
    Done["删除备份<br/>Studio 判定成功"]
    Restore["恢复旧程序与状态<br/>重启旧版本"]
    Fail["记录本次升级失败"]
    Click --> Job --> Swap --> Ready
    Ready -->|"是"| Stable
    Ready -->|"否"| Restore
    Stable -->|"是"| Done
    Stable -->|"否"| Restore
    Restore --> Fail
```

- **入口。** 环境卡片和各处升级提示上的“升级 Daemon”。只有环境所有者可以升级；共享给其他人的环境显示“请联系 {所有者} 升级”。目标是本次 Studio 发布指定的 Daemon 发行版。
- **流程。** 已注册的 Daemon 从 `control` 收到目标发行版，下载其官方安装脚本，交给 OS 级独立任务停止服务、校验并替换程序。安装与升级从 GitHub Release 下载官方资产，宿主需要能直接或经代理访问 GitHub。
- **成功判定。** 新版本在 2 分钟内以目标版本 `READY`，并在之后 60 秒内保持在线、进程没有重启。Daemon 在控制连接在线期间每 15 秒刷新一次就绪标记，断开即停止刷新，安装器据此观察。Studio 用同一标准判断：这 60 秒仍算更新在途，不受理新的调用和会话，界面显示“正在确认新版本”。
- **自动回退。** 安装器替换前保留旧程序和 Daemon 状态（调用与 Local 回合的 journal、配置缓存）各一份，成功后删除。判定失败时两者一起恢复，并重启旧版本；观察期内没有派发新工作，所以恢复状态不会丢失任何结果。本次升级的失败原因写入卡片目录的操作记录；恢复后的 Daemon 连回时向 Studio 报告结果。三个平台行为一致。
- **阻止条件。** 在途调用、IDE 命令和活动的 IDE 视图仍会阻止升级；按钮旁显示阻止原因，原因消除后可以再次升级。

## 5. 授权

授权由 Studio 决定、Daemon 执行，即策略决策点与策略执行点分离：Studio 决定谁能连接哪个 Daemon、能打开哪些流；Daemon 只按本地的授权表放行。开流时 Daemon 不询问 Studio，也不依赖宿主时钟；授权以租约形式保持，短暂断线不影响已建立的连接。

```mermaid
sequenceDiagram
    autonumber
    participant B as 浏览器标签页
    participant S as Studio
    participant D as Daemon
    B->>S: 申请连接（标签页公钥）
    S->>D: 新增连接授权（r1）
    D-->>S: 确认 r1
    S-->>B: 可以连接（Daemon 公钥）
    B->>D: 经中继或 P2P 建连（Noise IK）
    Note over D: 公钥持有有效的连接授权才受理
    B->>S: 登记上传操作
    S->>D: 新增 file 流授权（r2）
    D-->>S: 确认 r2
    S-->>B: 操作 ID
    B->>D: OPEN file（操作 ID）
    D-->>B: OPEN_ACK（本地核对）
    B->>D: 文件字节
    D-->>B: 回执消息
    loop 每 60 秒
        S->>D: 重新确认全部有效条目，租期续到 10 分钟后
    end
    S->>D: 撤销条目（撤权时）
    D-->>B: 中止相关流；连接授权被撤销时关闭连接
```

- **主体（subject）。** 端到端连接另一端的身份，由 Noise IK 握手证明。浏览器标签页以页面启动时生成的公钥为身份，Studio 把它绑定到登录用户；Daemon 以自己的静态公钥为身份。Studio 经 `control` 流与 Daemon 通信，本身受信任，它打开的流不查授权表。
- **授权条目（grant）。** 授权表是每个 Daemon 实例上的一组条目，分两类：
  - 连接授权：某个主体可以连接这个 Daemon。
  - 流授权：某个主体可以打开某种流、引用某个对象，例如 IDE 视图与 binding epoch、文件或命令的操作 ID。条目附带所属能力定义的参数，例如上传的目标路径与大小；基座不解释这些参数。
- **租约（lease）。** 每个条目在 Studio 最后一次确认它之后的 10 分钟内有效（与 IDE 视图租约相同），按 Daemon 本机的单调时钟计时。Studio 每 60 秒把当前全部有效条目重新确认一次，续上租期；能力协商完成后先确认一次。
- **新增。** Studio 立即下发新条目，Daemon 记入后回确认；Studio 收到确认后，才把“可以连接”或操作 ID 交给请求方，所以请求方开流时授权一定已经到达。10 秒内没有确认时，请求以“环境暂不可用”失败。
- **准入。** Noise IK 握手中发起方的公钥没有有效连接授权时拒绝连接；端到端连接的 `AUTH` 不带载荷，身份就是握手中的公钥。`OPEN` 的流类型与引用必须与该主体的一条流授权相符才回 `OPEN_ACK`，否则 `RST(UNAUTHORIZED)`；`OPEN` 自报的其他范围不被采信，以条目为准。复用现有连接反向开流时，接收 `OPEN` 的 Daemon 同样要有对端的连接授权与本次流授权；正向授权不授予反向开流权。在已受理流上回复数据不算反向开流。
- **撤销。** 用户退出登录、被移出空间、环境取消共享，或视图关闭、操作结束时，Studio 立即下发撤销。Daemon 中止依据该条目受理的流；连接授权被撤销时关闭该主体的整条连接。条目到期的处理相同。授权消息在 `control` 流上按发送顺序生效。
- **断线容忍。** 断线期间条目不再续期，最多再有效 10 分钟：
  - 网络抖动和 Studio 重启不打断已经走 P2P 的传输和 IDE。浏览器重新连上 Studio 后重新登记正在使用的公钥，Studio 在条目到期前重新确认。经中继的连接随 Studio 断开而中断，恢复后自动重连。
  - Studio 可达时撤销立即生效；Daemon 与 Studio 断开期间发生的撤权，最迟 10 分钟后随租约到期生效。
- 节点之间只认证节点身份，见 §9。

## 6. 能力基座

### 6.1 能力协商

```mermaid
sequenceDiagram
    autonumber
    participant D as Daemon
    participant S as Studio
    Note over D,S: 同一条已认证的管理 Mux 连接
    D->>S: control 流：READY
    S->>D: OPEN capabilities
    D-->>S: OPEN_ACK
    D->>S: capabilities 流：能力清单
    S-->>D: capabilities 流：启用清单、能力配置
    S->>D: control 流：确认有效授权条目
```

1. Studio 收到本次注册的 `READY` 后，在原 `/ws/daemon` Mux 会话上打开一条 `capabilities` 流（级别 0，开流参数为空）。这只分配流编号、发送 `OPEN` 帧，不新建 WebSocket，不重复 Noise 握手、注册或改变路由代次。
2. `OPEN_ACK` 只表示受理了流。Daemon 随后发送能力清单，每项携带名称、契约版本和可选的能力数据，例如 `ide` 使用的 code-server 构建。Studio 只启用自己实现的同名同版本、且满足附带条件的能力，回复启用清单。
3. 协商成功后，Studio 复用这条流下发配置、派发能力消息，在 `control` 上确认当前有效授权。**启用不等于授权或建连**：例如 `ide` 可用，不会因此给任何人打开视图、创建 `relay` 流或启动 ICE。只有实际使用且获得授权时才开业务流，由连接层选择路线（§3.3）。

- **清单属于本次连接。** 一条就绪的管理连接只需要一条 `capabilities` 流。重连后重新协商；宿主缺少 CLI 等运行条件由能力报告，不改变能力的协议定义。
- **失败按实际原因报告。** 开流被拒、超时或清单无效，都属于协商失败。未确认清单就不派发依赖它的工作；只要 `control` 健康，仍能诊断和升级。连接断开按连接故障处理，不尝试另一套协议。

### 6.2 路由、调用与配置

- **路由。** 基座以外的流交给能力基座：对端不是 Studio 时，先由基座按 §5 核对授权，再按类型交给所属能力。`capabilities` 的协商消息由能力基座处理；协商后，能力消息标明所属能力，按名称分派。已获授权但能力未启用的流以 `RST(REFUSED_STREAM)` 拒绝；发往未启用能力的消息回错误，都不关闭连接。
- **调用。** 工具类能力共用能力基座的调用生命周期：派发、开始、进度、完成或失败、取消、断线后恢复，包括调用记录去重和执行退出证明。每个工具只提供参数格式和执行逻辑。
- **配置。** 配置按能力分开：Studio 每次发送一项能力的完整配置及其版本号，Daemon 回报已应用的版本或错误。代理地址属于基座，仍经 `ENVIRONMENT_CONFIG` 下发。

### 6.3 版本规则

- **一项能力一个版本。** Studio 每项能力只实现一个版本，版本相同才启用。
- **改了就升能力版本。** 每项能力的消息定义放在自己的 proto 文件中，工具的参数格式放在自己的 schema 文件中；门禁计算这些文件的摘要并与登记的能力版本对照，漏升即失败。只改行为语义、不改定义时同样要升版本，由评审把关。能力契约版本不等于软件发行版本。
- **跨 Daemon 操作要求两端都启用。** 文件复制和跨环境命令涉及两个 Daemon，Studio 只在两端都启用了该能力时授权；Studio 只实现一个版本，所以两端版本必然相同。
- **浏览器不单独协商。** 浏览器与 Studio 同版本（§2.3），Studio 只为已启用的能力签发授权，所以浏览器打开的流一定属于 Daemon 已启用的能力。

### 6.4 能力停用时的表现

| 场景 | 表现 |
| --- | --- |
| 打开 IDE | IDE 窗格显示升级提示（§8.6） |
| 发送附件 | 附件入口提示“此环境需要升级 Daemon 才能上传附件” |
| Agent 调用工具 | 工具结果说明该环境的 Daemon 不支持此工具、需要升级；对话中显示升级入口 |
| Local Agent 回合 | 发送前提示需要升级 |
| 环境卡片 | 区分管理连接状态与不可用的能力；需要更新发行版时，所有者可直接升级 |

## 7. 流类型

下表列的是**流类型，不是预先建立的一组流**。类型的所属模块定义开流参数、级别和两个方向的正文；每次实际 `OPEN` 才在指定连接中产生一个流实例。正文使用 §3.1 的读写器，“→”指开流方发往接收方，“←”指反方向。

| 类型 | 所属 | 开流方 → 接收方 | 级别 | 开流参数 | 正文 |
| --- | --- | --- | --- | --- | --- |
| `control` | 基座 | Daemon → Studio | 0 | 无，身份来自连接认证 | 双向 protobuf 消息：状态、代理配置、升级、授权、打洞信令 |
| `events` | 基座 | 浏览器 → Studio | 1 | 无 | 双向 JSON 消息：订阅、快照、增量、申请连接、打洞信令 |
| `relay` | 基座 | 发起方 → Studio，节点 → 下一跳 | 1 | 目标 Daemon 与路由代次 | 一条 overlay 连接的双向字节（§3.5） |
| `rpc` | 基座 | 节点 → 节点 | 1 | 调用名与目标（§9） | → 一条请求消息；← 一条响应消息 |
| `capabilities` | 能力基座 | Studio → Daemon | 0 | 无 | → 启用清单、能力配置、调用与控制消息；← 能力清单、配置回执、调用事件与结果。均为 protobuf 消息 |
| `agent-turn` | `local-agent` | Studio → Daemon | 1 | 回合 ID、执行 ID、流代次与已提交游标 | ← 回合事件消息；→ 游标确认消息 |
| `ide-http` | `ide` | Studio → Daemon，可先经节点间连接 | 1 | 视图、binding epoch、方法、路径、请求头 | → 请求体字节；← 一条响应头消息，之后是响应体字节 |
| `ide-data` | `ide` | 浏览器 → Daemon | 1 | 视图、binding epoch、VS Code 连接参数 | 双向字节：一条 VS Code 数据连接 |
| `file` | `file` | 浏览器或 Daemon → Daemon | 2 | 操作 ID | 上传：→ 文件字节，← 一条回执消息；下载：← 文件字节 |
| `exec` | `exec` | Daemon → Daemon | 2 | 操作 ID | → 输入与续期消息；← 输出与退出结果消息 |

新增流类型由所属能力登记开流参数、级别和两个方向的正文格式；Mux 不解析参数和正文。

## 8. IDE 能力

```mermaid
flowchart TB
    IF["浏览器 · IDE iframe<br/>VS Code 工作台"]
    Static["Studio · 静态资源<br/>/ide-static/版本/"]
    Gateway["Studio · IDE 网关<br/>HTTP 短请求"]
    Page["浏览器 · Studio 页面<br/>持有到 Daemon 的连接"]
    Daemon["宿主机 · Daemon<br/>ide 能力"]
    CS["宿主机 · code-server<br/>只监听 127.0.0.1"]
    IF -->|"① 工作台 JS、CSS"| Static
    IF -->|"② 页面、扩展<br/>与宿主文件资源"| Gateway
    IF -->|"③ MessagePort"| Page
    Gateway -->|"ide-http 流"| Daemon
    Page ==>|"ide-data 流<br/>P2P 或中继"| Daemon
    Daemon -->|"HTTP"| CS
    Daemon ==>|"WebSocket"| CS
```

① 是所有环境共用的工作台资源；② 是每个窗口自己的页面、扩展资源和宿主上的文件资源；③ 之后的粗线是 VS Code 的数据连接。

### 8.1 资源与数据分开走

| 类别 | 内容 | 路径 |
| --- | --- | --- |
| 工作台静态资源 | JS、CSS、字体、内置语言资源 | Studio 直接提供，长期缓存，所有窗口和环境共用 |
| 工作台页面 | 每个窗口的 HTML 与启动配置 | Studio 短请求 → Daemon → 本机 code-server |
| 宿主文件资源 | 宿主上的图片、图标主题、扩展资源、语言包 | Studio 短请求 → Daemon → 本机 code-server |
| 数据 | 文件、终端、搜索、扩展宿主、调试 | 浏览器 ↔ Daemon 连接上的 `ide-data` 流 → 本机 code-server |
| Webview | 扩展界面、Markdown 预览 | 页面来自静态资源，内容经数据连接；依赖 Service Worker |

- **静态资源。** Studio 共享的是工作台核心：`out/`、`resources/` 与工作台在浏览器中加载的 `node_modules/` 包；扩展随宿主平台不同，属于宿主文件资源。Studio 构建时下载 [`daemon/runtime-manifest.json`](../daemon/runtime-manifest.json) 固定版本的五个平台归档并校验 SHA-256，逐文件比较核心资源，任何文件不同即构建失败；通过后发布在 `/ide-static/<code-server 版本>/` 下，响应 `Cache-Control: public, max-age=31536000, immutable`。
- **短请求。** 每个 HTTP 请求对应 Daemon ↔ Studio 连接上的一条 `ide-http` 流；Daemon 连在其他节点时经节点间连接转发。请求沿用现有网关的登录 Cookie、视图归属与 bootstrap 校验。Studio IDE 网关只处理这类 HTTP 短请求，不转发 WebSocket。

### 8.2 code-server 桥

code-server 是 ide 能力管理的外部进程。ide 能力只通过 code-server 桥与它交互；桥由三个本机接口组成，全部只在 127.0.0.1 上，凭据由 Daemon 在启动 code-server 时生成、只留在本机。

| 接口 | 方向 | 用途 |
| --- | --- | --- |
| 管理接口 | Daemon → code-server | 登记、换绑、关闭视图，查询视图状态 |
| 视图入口 | Daemon → code-server | 接收转来的工作台请求和 VS Code 数据连接，按视图与 binding epoch 分发 |
| 工作台桥 | code-server → Daemon | 扩展宿主里的 `kk-studio-ide-bridge` 扩展连回 Daemon，执行切换目录、打开附件、备份未保存文档等工作台命令 |

- 三个接口随 Daemon 一起发布：code-server 版本由 Daemon 的运行时清单固定，桥扩展在 Daemon 归档里，所以它们总与 ide 能力同版本，不单独协商。
- Daemon 受理 `ide-data` 后连接本机 code-server，附上 code-server 的会话凭据（浏览器不持有），并以 `skipWebSocketFrames=true` 让 code-server 直接收发 VS Code 协议字节；之后双向转发原始字节。
- 受管 code-server 以 `--disable-proxy` 启动，不提供端口代理，视图入口只承载 VS Code 自身的流量。

### 8.3 浏览器侧接入

- code-server 补丁让受管视图的工作台使用父页面提供的 `webSocketFactory`。VS Code 每次需要数据连接时，iframe 向 Studio 页面申请一个 `MessagePort`；Studio 页面在本标签页到该 Daemon 的连接上打开 `ide-data` 流并与之对接。iframe 不持有连接或密钥。工作台因此只在 Studio 页面的 IDE 窗格中运行；在顶层直接打开视图地址时没有数据连接，显示“请在 Studio 中打开”。
- 第二个补丁把页面中核心静态资源的地址改为 Studio 的共享路径，由请求头传入并校验。受管视图不注册 code-server 自带的 PWA Service Worker，也不引用动态生成的 `manifest.json`。

### 8.4 视图授权

- 视图绑定是授权表中的一条流授权：主体是打开视图的标签页，引用是视图 ID 与 binding epoch。标签页仍持有视图、用户仍能使用该环境时，Studio 随每 60 秒的确认续期；确认失权时立即撤销。
- 绑定被撤销或到期时，Daemon 中止它的 `ide-data` 流，视图按 [IDE](modules/ide.md) 的到期回收规则处理。视图身份、binding epoch、`VIEW_IN_USE` 与安全回收规则不变。

### 8.5 路线切换与断线

- 连接改换路线时，Studio 页面关闭旧路线上的 `ide-data` 流；VS Code 用 reconnectionToken 立即经新路线重连，会话与未保存内容保留。VS Code 只在 40 秒没有收到数据时才显示断线提示，所以切换不打扰用户。
- 浏览器 ↔ Daemon 连接断开后同样由 VS Code 续接；超过 VS Code 的续接期限后才需要重新打开窗口。

### 8.6 版本匹配

- ide 能力在协商时附带 code-server 版本。IDE 能打开的条件是：ide 能力版本相同，并且 code-server 版本等于 Studio 内置工作台的版本。VS Code 握手会拒绝版本不同的客户端，所以 Studio 在协商时就判断。
- 条件不满足只影响 IDE。窗格说明不匹配的是 IDE 能力契约还是 code-server 构建。若安装 Studio 指定的 Daemon 发行版可解决，所有者看到升级按钮与进度，其他成员看到“请联系 {所有者} 升级”；升级后重新协商，确认 IDE 可用才打开窗格。

### 8.7 部署模式

| 部署 | 工作台与文件 | IDE | P2P |
| --- | --- | --- | --- |
| 可信 `https://` | 可用 | 全部功能 | 网络允许时 |
| 浏览器本机 `http://localhost` | 可用 | 全部功能 | 网络允许时 |
| 受信局域网 `http://<IP>` | 可用 | Webview 与剪贴板读取以外的功能 | 网络允许时 |

局域网 HTTP 下，连接、加密与 IDE 数据都不依赖安全上下文。依赖安全上下文的浏览器接口不可用：Webview 依赖 Service Worker，显示“需要 https 或 localhost”；菜单中的粘贴等剪贴板读取操作不可用。

## 9. 多节点

- **节点间连接。** 两个节点首次需要转接或内部调用时建连，两个方向的流复用这条连接，空闲 60 秒后释放；双方同时建连时按 §3.2 选择同一条。连接用集群 HMAC 认证节点身份，并核对双方 Studio 版本相同，不同则拒绝；承载沿用[多节点内部 TLS](operations/deployment.md#多节点内部-tls)，连接层不加 Noise。
- **三种流。** `relay` 转接 overlay 连接，`ide-http` 转发 IDE 短请求，`rpc` 承载一次请求与响应。每个流的 `OPEN` 带目标：环境路由（环境 ID 与路由代次）、浏览器连接（连接 ID）或载荷 ID。接收节点只处理本机持有的目标，其余按 §3.5 规则 3 拒绝。现有 `/internal/...` HTTP 端点全部删除。
- **整体升级。** 集群内所有节点必须同版本。升级 Studio 时先停止全部旧节点，再启动新版本节点；不同版本的节点之间建不起节点间连接。

## 10. 落地顺序

1. **code-server 先发布。** 加入 §8.3 的两个补丁，按五平台候选 → 正式 Release 发布新的 kk 版本。
2. **kk-studio 在一个版本内完成：**
   1. Mux 库：三端的消息与字节读写器，各流类型改用它们并删除自写的分界；`file` 的开流参数与回执改用 protobuf；加权轮转、批量在途额度与承载写入队列上限；每对端点一条连接与同时建连的收敛。
   2. 基座：注册、管理就绪与 `control` 流；端到端连接对象、路线状态、P2P 网络配置与“仅中继”；授权条目与租约取代单次连接票据和 `IDE_LEASE` 续期轮次；升级的稳定性观察与自动回退；`/ws/client` 核对前端构建版本。
   3. 能力基座：`capabilities` 流上的协商、配置与调用；流和消息按能力登记路由，连接层删除按业务类型的分支；各能力的消息定义拆到自己的 proto 文件，加版本摘要门禁。
   4. 能力迁入：工具、`file`（附件、`env cp`）、`exec`（`env exec`）、`local-agent`、`ide`、`lsp`、`mcp`。
   5. IDE：Studio 共享静态资源与五平台一致性门禁；`ide-http`、`ide-data` 与父页面桥接；code-server 以 `--disable-proxy` 启动；删除网关的 WebSocket 数据面。
   6. 节点间连接：每对节点按需复用一条双向连接；`relay`、`ide-http`、`rpc` 按目标寻址，核对节点版本；删除内部 HTTP 端点。
   7. 界面：环境卡片连接行、附件与 IDE 路线、能力停用提示、升级进度与“正在确认新版本”、环境的“仅中继”设置。
3. **发布与部署。** runtime manifest 固定已验收的 code-server 发行版。主仓全量 CI 通过后，按确定的发行号发布 Studio 与 Daemon，核对 Daemon 五平台归档及 SHA-256；多节点部署按 §9 整体切换。

## 11. 验收

- **连接复用。** 分开统计按端点建立的承载、Mux 会话及每次 `OPEN`。固定同一条可用路线，在同一标签页向同一 Daemon 并发传两个文件并打开 IDE；业务流数增加，不重复建立端到端会话或跨节点承载。两个 Daemon 或两个 Studio 节点相向建连后，两个方向的新流使用同一条连接；反向 `OPEN` 缺少对应授权时拒绝。最后一条流结束后，三类按需连接在 60 秒后释放，常驻控制连接保持。
- **路线。** 覆盖仅中继、打洞失败、P2P 中途断开后回到中继。切换到 P2P 后新流走 P2P、已受理的文件流留在原路线完成；指定 UDP 端口与局域网 STUN 时，局域网内能打通 P2P；“仅中继”环境不给其他成员转发打洞信令。
- **授权。** Studio 可达时，撤权后相关流立即关闭；Daemon 与 Studio 断开 30 秒和 5 分钟时，已有 P2P 流不中断，断开期间的撤权最迟 10 分钟生效；断开超过 10 分钟后，端到端连接全部关闭；Studio 重启后，走 P2P 的 IDE 不中断；宿主时钟偏差数小时不影响建连；没有连接授权的公钥建不起连接；`OPEN` 自报的范围不被采信。
- **公平。** 在限速 20 Mbit/s、RTT 50 ms 的链路上分别上传 1 个和同时上传 4 个大文件，IDE 终端回显延迟的 p95 增加不超过 150 ms，文件总吞吐不低于链路带宽的 80%。
- **IDE。** 在顶层打开工作台时显示“请在 Studio 中打开”；两个环境、多个窗口下静态资源只从 Studio 下载一次；五平台一致性门禁随构建运行；路线切换时不出现 VS Code 断线提示；终端持续大量输出时，主线程长任务总时长比经网关转发时增加不超过 20%；局域网 `http://<IP>` 下核心 IDE 可用，Webview 显示需要 https 或 localhost；端口代理路径不可用。
- **协商。** 从注册到协商结束只观察到一次 `/ws/daemon` 建连、一次 `AUTH/REGISTER`，`capabilities` 的 `OPEN` 与原 `control` 属于同一 Mux 会话；仅启用能力时不出现 `relay` 或 ICE 请求。清单为空或协商失败均不派发业务；只要管理连接健康，原 `control` 仍能上报心跳和响应管理请求。拒绝不匹配的控制协议，不登记在线路由。
- **能力。** 清单里多出未识别的能力时，其余匹配能力仍启用；只有 IDE 能力契约或 code-server 构建不匹配时，只停用 IDE，文件、命令和 Agent 照常可用。能力定义改变而版本未升时门禁失败。
- **升级与回退。** 新版本无法 `READY`，或 `READY` 后 60 秒内崩溃时，自动恢复旧程序与状态并重新在线，Studio 显示升级失败；观察期内不派发新工作；区分宿主已恢复备份与 Studio 已确认恢复后的进程在线。
- **多节点。** 浏览器与 Daemon 连在不同节点时，文件、IDE 和命令可用；已建连的节点对双向复用同一条连接；不同版本的节点无法互连，Studio 升级后旧标签页重连时提示刷新；按浏览器连接和载荷寻址的 `rpc` 到达正确节点。
- **环路。** 两个节点的路由互相指向对方时，流在第二个节点被拒绝而不是来回转发；在 overlay 连接或 P2P 连接里打开 `relay`、要求 Daemon 把 `relay` 转给其他 Daemon，都被拒绝。
