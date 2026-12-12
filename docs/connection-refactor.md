# Daemon 分层、统一连接与 IDE

**浏览器、Studio 节点和 Daemon 之间的五类双向长连接统一使用 Mux。同一对端点复用连接，不为每项能力单独建连。** 例如，Daemon 注册就绪后，Studio 在原连接上打开 `capabilities` 流，决定可以使用哪些能力；直到用户传文件或打开 IDE，才需要浏览器到 Daemon 的连接。

本文从建连、授权和能力协商解释这套协议。部署和使用见 [Environment Daemon 安装与运行](operations/environment-daemon.md) 与 [IDE](modules/ide.md)；帧格式和流控见 [Mux 线协议](modules/mux.md)。

## 1. 使用连接和能力

| 场景 | 结果 |
| --- | --- |
| 第一次传文件或打开 IDE | 立即经中继可用；后台打洞成功后自动改走 P2P，P2P 断开后自动回到中继 |
| 环境卡片 | 一行“连接 · 空闲／连接中／P2P／中继”，表示本标签页到该 Daemon 的连接 |
| 文件传输与 IDE | 附件进度显示该传输的路线，IDE 窗格显示环境当前的连接路线 |
| Studio 短暂不可达 | 已经走 P2P 的传输和 IDE 继续工作 |
| 打开多个 IDE 窗口 | 工作台资源只下载一次，所有环境共用浏览器缓存 |
| 局域网 `http://<IP>` 部署 | 工作台、文件和 IDE 可用；Webview 与剪贴板读取需要 https 或 localhost |
| IDE 端口预览 | 不提供 |
| 共享环境 | 默认允许 P2P；所有者可设为仅中继，其他成员的连接只走中继 |
| 已注册的环境缺少某项能力，或能力契约不匹配 | 只停用该项，界面提示升级；其他已启用的能力照常工作 |
| 升级 Daemon | 环境所有者在 Studio 一键升级；验证失败时自动恢复升级前的程序与状态 |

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
- **其余连接不重复能力协商。** 浏览器的代码随 Studio 下发：前端连接 `/ws/client?build=<version>`，Studio 核对构建版本。不匹配时，Studio 接受 WebSocket 后立即以 `4000` / `STUDIO_VERSION_CHANGED` 关闭；浏览器停止自动重连并提示刷新。Studio 节点之间只接受同版本（§9）。浏览器与 Daemon、Daemon 与 Daemon 之间只使用 Studio 为双方都启用的能力（§6.3）。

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
2. 授权允许 P2P 时，由连接发起方在后台发 offer。每条对等连接同时最多进行一次 P2P 升级。升级期间收到中继的 `GOAWAY` 时，发起方等待本次升级结果，不重新拨中继，也不另发 offer。浏览器用 `p2p-offer` / `p2p-answer` 事件，Daemon 用 `control` 上的 `P2pSignal`（`P2P_SIGNAL`）；Studio 核对目标实例、发起方授权和环境策略，再把 offer、公钥和网络参数交给目标 Daemon，按信令 ID 转回答复或失败。ICE 候选随 SDP 一次发送；浏览器在收集完成或 1 秒窗口到期时使用已有候选，若尚无候选则继续等待收集完成或建连超时，不发送空候选 offer。可靠有序的 DataChannel `kk-studio-mux` 打通后，在其上建立新的 Noise IK + Mux 会话。新流改走 P2P，中继会话发 `GOAWAY`，等在途流结束后关闭。浏览器主动关闭仍走中继的 IDE 数据流，由工作台重连（§8.5）。打洞沿用同一连接授权。
3. P2P 断开时，若仍有业务需要，回到连接中并重新经中继建连，建好后路线变为中继；随后按 30 秒起、最长 5 分钟的退避重新打洞。断开时没有业务需要就回到空闲。
4. 打洞失败时继续使用中继。

以同节点中继为例：浏览器和 Daemon 都已连到同一个 Studio 时，两段各开一条 `relay` 流，就可以在其中建立一条端到端 Mux 会话；不用新增 WebSocket。跨节点但节点对尚未连接时，首次转接才需建立节点间承载。改走 P2P 时，才为这对端点建立独立的 WebRTC 承载，而不是为每个文件或 IDE 窗口各建一条。

连接层报告实际路线，取值为空闲、连接中、P2P、中继（英文 `Idle`、`Connecting`、`P2P`、`Relay`）。环境就绪时，环境卡片的一行“连接 · 路线”表示本标签页新流会走的路线；IDE 窗格同样显示新流会走的路线，附件进度则显示该次传输的实际路线。例如，新流已改走 P2P，仍在中继上传输的文件继续显示“中继”。Daemon 离线时，环境卡片只显示离线状态。

- **P2P 的网络条件。** 局域网内的 P2P 要求 Daemon 主机能收到入站 UDP。Studio 的部署配置提供 STUN 服务器和 Daemon 的 P2P UDP 端口，随打洞信令下发。Daemon 也公布 loopback host candidates，使同一宿主上的对等端能尝试直连。STUN 可以指向局域网内的服务器；指定端口时，Daemon 的全部 P2P 连接共用这一个端口，便于在防火墙放行；不指定时随机选择。
- **仅中继。** P2P 会让两端得知对方的 IP 地址。共享环境默认允许 P2P；只有环境所有者能设置“仅中继”（`PUT /api/platform/environments/{id}` 的 `relayOnly`）；其他成员使用该环境时只走中继，不启动 ICE。跨 Daemon 操作同时检查源和目标环境。

### 3.4 公平调度

```mermaid
flowchart TB
    P0["级别 0<br/>control、capabilities"]
    P1["级别 1<br/>events、relay、rpc<br/>agent-turn<br/>ide-http、ide-data"]
    P2["级别 2<br/>file、exec"]
    Quota["批量在途额度<br/>每方向 256 KiB"]
    WRR["加权轮转<br/>同级按流轮转<br/>每次最多 16 KiB"]
    CF["控制帧<br/>WINDOW_UPDATE、PING<br/>FIN、RST …"]
    Queue["承载写入队列<br/>按承载施加背压"]
    Carrier["承载<br/>TCP 或 SCTP<br/>负责拥塞控制"]
    P0 -->|"权重 8"| WRR
    P1 -->|"权重 4"| WRR
    P2 --> Quota
    Quota -->|"权重 1"| WRR
    WRR --> Queue
    CF -->|"优先发送"| Queue
    Queue --> Carrier
```

- 非 `DATA` 帧优先发送，`FIN` 不越过本流待发的 `DATA`。
- `DATA` 按级别加权轮转：级别 0（控制）、1（交互）、2（批量）的权重为 8、4、1，按字节分配发送机会；某一级没有数据时，其余级别用满带宽。同一级别内按流轮转，每轮每流最多一帧（不超过 16 KiB）。
- **批量在途额度。** 一条连接在每个方向上为级别 2 的流共享 256 KiB 在途额度；对端仅通过连接级 `WINDOW_UPDATE` 的 `0x01` 标志返还这份额度。
- **承载写入队列。** 调度器外的写入队列由各承载施加背压；WebSocket 与 DataChannel 的具体发送门限见 [Mux 流控与调度](modules/mux.md#流控与调度)。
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
2. Daemon 在已认证的连接上打开唯一的 `control` 流。Studio 下发基座配置（代理地址和共享的 Bash 路径）；Daemon 应用配置、备好流处理器，然后发送 `READY`，报告发行版本、宿主信息与运行状态。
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
    Job["下载安装脚本<br/>交给 OS 独立任务"]
    Swap["备份程序与状态<br/>替换程序并启动"]
    Ready{"2 分钟内<br/>READY？"}
    Stable{"之后 60 秒<br/>持续在线？"}
    Done["删除备份<br/>Studio 判定成功"]
    Restore["恢复升级前的<br/>程序与状态<br/>重启 Daemon"]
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
- **自动回退。** 安装器在替换程序前备份当前程序和受管状态（调用记录、配置缓存），升级成功后删除备份。验证失败时，安装器恢复升级前的程序与受管状态并重启 Daemon。本次升级的失败原因写入卡片目录的操作记录；恢复后的 Daemon 连回时向 Studio 报告结果。三个平台行为一致。
- **阻止条件。** 在途调用、IDE 命令和活动的 IDE 视图仍会阻止升级；按钮旁显示阻止原因，原因消除后可以再次升级。

## 5. 授权

授权由 Studio 决定、Daemon 执行，即策略决策点与策略执行点分离：Studio 决定谁能连接哪个 Daemon、能打开哪些流；Daemon 只按本地的授权表放行。开流时 Daemon 不询问 Studio，也不依赖宿主时钟；授权以租约形式保持，短暂断线不影响已建立的连接。

```mermaid
sequenceDiagram
    autonumber
    participant B as 浏览器标签页
    participant S as Studio
    participant D as Daemon
    B->>S: file-grant（标签页公钥、上传操作 ID）
    S->>D: GrantUpdate（连接授权与 file 流授权）
    D-->>S: 应用后 GrantAck（sequence）
    S-->>B: file-grant-result（目标实例、公钥、P2P 参数）
    B->>D: 先经中继建连（Noise IK）
    Note over D: 公钥持有有效的连接授权才受理
    B->>D: OPEN file（操作 ID）
    D-->>B: OPEN_ACK（本地核对）
    loop 传输仍在进行时，每 60 秒续期
        B->>S: 传输中重发同一 file-grant
        S->>D: GrantUpdate（续期）
        D-->>S: GrantAck（sequence）
    end
    alt 传输完成
        D-->>B: 文件回执
    else 权限撤销
        S->>D: GrantUpdate（撤销条目）
        D-->>B: 中止流；连接授权被撤销时关闭连接
    end
```

- **主体（subject）。** 端到端连接另一端的身份，由 Noise IK 握手证明。浏览器标签页以页面启动时生成的公钥为身份，Studio 把它绑定到登录用户；Daemon 以自己的静态公钥为身份。Studio 经 `control` 流与 Daemon 通信，本身受信任，它打开的流不查授权表。
- **授权键。** `GrantKey` 由 32 字节 X25519 `subject_key`、`stream_type` 与 `reference` 组成。连接授权后两项为空；流授权按 `file` / `exec` 的操作 ID 或 `ide-data` 的视图 ID 查找。重列同一个键会续期并替换 `binding_epoch` 和能力参数；未列出的键保留原租期。
- **下发与确认。** `GrantUpdate` 在 `control` 上传送，每条连接的 `sequence` 为正且递增。Daemon 应用后回 `GrantAck{sequence}`。Studio 只接受当前管理连接按发送顺序返回的 ACK；旧连接的同序号回复无效。10 秒未确认，请求以环境暂不可用失败。浏览器文件授权在下发前和确认后都复核登录与访问权限，通过后才返回成功。
- **续期。** 租约从 Daemon 应用更新时起计 10 分钟，使用本机单调时钟。Studio 每 60 秒续发持有者仍在的授权，并在新管理连接能力协商 `Applied` 后立即重发。浏览器对每笔活动传输每 60 秒以及 `/ws/client` 重连后重发同一 `file-grant`。Studio 按文件操作独立跟踪活性，连接断开时停止为其续期；每 30 秒检查一次，超过 125 秒未重发的操作停止续期。IDE 需有效的浏览器使用证明；跨环境操作需仍有活动执行。Studio 与流授权一起发放并续期连接授权。
- **准入。** Noise IK 握手中发起方的公钥没有有效连接授权时拒绝连接；端到端连接的 `AUTH` 不带载荷，身份就是握手中的公钥。`OPEN` 的流类型与引用必须与该主体的一条流授权相符才回 `OPEN_ACK`，否则 `RST(UNAUTHORIZED)`；`OPEN` 自报的其他范围不被采信，以条目为准。复用现有连接反向开流时，接收 `OPEN` 的 Daemon 同样要有对端的连接授权与本次流授权；正向授权不授予反向开流权。在已受理流上回复数据不算反向开流。
- **撤销。** 登出、账号停用、空间或环境授权丢失、IDE 绑定关闭或换绑、所属执行结束时，Studio 下发撤销。只要同一主体在该 Daemon 实例上还有流授权，就保留其连接授权；逐键以最后排队的更新为准，计入仍有效的已确认条目和未超时、待确认的新增条目，不计已排队撤销的条目。最后一条流授权被撤销时，一并撤销连接授权。Studio 逐条复核该实例上的活动中继，只关闭已无对应连接授权的中继。文件传输完成后浏览器停止重发该操作的授权请求，让租约自然到期，不撤销已登记的上传回执。流授权撤销或到期时重置由该条目准入的流；连接授权撤销或到期时关闭该主体的端到端连接。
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
    S-->>D: capabilities 流：启用清单（Select）
    D-->>S: capabilities 流：Applied
    Note over S: 持久化当前连接的启用集合
    S->>D: capabilities 流：CAPABILITY_CONFIG（按能力）
    S->>D: control 流：GrantUpdate（重发有效授权）
    D-->>S: capabilities 流：CAPABILITY_CONFIG_RESULT（按能力独立回报）
```

1. Studio 收到本次注册的 `READY` 后，在原 `/ws/daemon` Mux 会话上打开一条 `capabilities` 流（级别 0，开流参数为空）。这只分配流编号、发送 `OPEN` 帧，不新建 WebSocket，不重复 Noise 握手、注册或改变路由代次。
2. `OPEN_ACK` 只表示受理了流。Daemon 随后发送能力清单，每项携带名称、契约版本和可选的能力数据，例如 `ide` 使用的 code-server 构建。Studio 只启用自己实现的同名同版本、且满足附带条件的能力，回复启用清单。
3. Daemon 应用启用清单后回复 `Applied`；Studio 将启用集合随当前 `READY` 连接持久化，并重发授权。Studio 复用 `capabilities` 派发能力消息。**启用不等于授权或建连**：例如 `ide` 可用，不会因此给任何人打开视图、创建 `relay` 流或启动 ICE。只有实际使用且获得授权时才开业务流，由连接层选择路线（§3.3）。

- **清单属于本次连接。** 一条就绪的管理连接只需要一条 `capabilities` 流。重连后重新协商；宿主缺少 CLI 等运行条件由能力报告，不改变能力的协议定义。
- **失败按实际原因报告。** 开流被拒、超时或清单无效，都属于协商失败。协商尚未确认或能力流已关闭时，Studio 将能力清单视为未知，依赖能力的调用暂时不可用；只有当前有效清单明确未启用某项能力时，才报告该能力未启用。只要 `control` 健康，仍能诊断和升级。连接断开按连接故障处理，不尝试另一套协议。

### 6.2 路由、调用与配置

- **登记与路由。** Go 入口通过 `productionRegistrations` 登记能力名称、版本、消息及执行操作、各流类型与优先级和处理器；Studio 的 `EnvironmentCapabilityRegistry` 用同一版本清单决定是否启用，IDE 还核对 code-server 构建。对端业务流先按 §5 核对授权，再按登记路由。未登记、优先级不符或能力未启用的流以 `RST(REFUSED_STREAM)` 拒绝；授权缺失以 `RST(UNAUTHORIZED)` 拒绝。业务消息未获准时回复 `ERROR`，无效的能力流协议以 `PROTOCOL_ERROR` 重置该流；不因此关闭管理连接。
- **调用。** 工具共用派发、进度、终态、取消及对账机制；Studio 不派发未启用的宿主工具，工具失败类型为 `CAPABILITY_UNAVAILABLE`。`mcp` 独立参与协商，启用后才允许 `mcp.list` / `mcp.call`；前者可按服务筛选，后者按 `server.tool` 选择宿主工具。
- **基座配置。** `control` 上的 `ENVIRONMENT_CONFIG` 携带配置版本与两个设置：`proxy_url` 和 `bash_executable`。Bash 路径是宿主执行共享的设置，属于基座。Daemon 只在本地缓存这份基座配置；缓存不可读或校验失败时记录警告并忽略，以初始配置继续启动。
- **能力配置。** MCP、LSP 和 Local Agent 分别在 `mcp.proto`、`lsp.proto` 和 `local_agent.proto` 定义 `McpConfiguration`、`LspConfiguration` 和 `LocalAgentConfiguration`。Studio 在收到 `Applied` 后以及环境配置更新时，经 `capabilities` 流为每项已启用且可配置的能力单独发送一条 `CAPABILITY_CONFIG`，包含能力名、当前环境配置版本及该能力的完整 protobuf 配置。Daemon 独立应用，回 `CAPABILITY_CONFIG_RESULT` 确认已应用版本，或携带该次版本和错误码及可选字段。某项配置被拒绝时该能力继续使用此前生效的配置，不回滚其他能力；能力配置不写入本地缓存。
- **大小与诊断。** 保存配置前，Studio 对基座和每项能力各自序列化后的信封单独校验消息上限和出站成帧预算：每条配置消息连同 4 字节长度前缀不得超过 16 MiB。Studio 将能力配置问题随当前 `READY` 连接持久化；任一节点都能为所有者显示该连接的诊断（§6.4）。

### 6.3 版本规则

- **一项能力一个版本。** Studio 每项能力只实现一个版本，版本相同才启用。
- **改契约时升能力版本。** 协议目录中，`control.proto` 定义基座消息，`host.proto` 定义共享的能力宿主协议，`exec.proto`、`file.proto`、`ide.proto`、`local_agent.proto`、`lsp.proto`、`mcp.proto` 定义对应能力消息；工具的 JSON Schema 随各工具登记。门禁按清单的源文件计算 SHA-256，与基准比较：摘要变了但版本未升、版本回退或生成产物过期都会失败。修改契约后先递增 [`capability-versions.json`](../platform/daemon-server/src/main/protocol/capability-versions.json) 中所有受影响条目的 `version`，再运行 [`scripts/dev/verify/generated-contracts/write.sh`](../scripts/dev/verify/generated-contracts/write.sh) 刷新摘要与 Go 副本；共享 `host.proto` 会影响多个条目。只改语义也要升版本，由评审把关。能力版本独立于发行版本。
- **跨 Daemon 操作要求两端都启用。** 文件复制和跨环境命令涉及两个 Daemon，授权时 Studio 从数据库读取两端各自当前 `READY` 连接上持久化的协商启用集合，并核对 Daemon 实例；只有两端都启用了对应能力才授权，不向 owner 节点发 RPC 探测。Studio 每项能力只实现一个契约版本，因此两端版本相同。
- **浏览器不单独协商。** 浏览器与 Studio 同版本（§2.3），Studio 只为已启用的能力签发授权，所以浏览器打开的流一定属于 Daemon 已启用的能力。

### 6.4 能力停用时的表现

| 场景 | 表现 |
| --- | --- |
| 打开 IDE | IDE 窗格显示升级提示（§8.6） |
| 发送附件 | 附件入口不可用；所有者看到升级提示，共享成员被引导联系环境所有者 |
| Agent 调用工具 | 工具结果说明该环境的 Daemon 不支持此工具、需要升级；对话中显示升级入口 |
| Local Agent 回合 | 发送前阻止提交；所有者看到升级提示，共享成员被引导联系环境所有者 |
| 环境卡片 | 区分管理连接状态与不可用的能力；所有者可直接升级 |

个人环境的 `EnvironmentDTO.capabilities` 与空间内环境（含共享环境）的 `ChatSpaceEnvironmentDTO.capabilities` 使用相同的 `{name, enabled}` 条目：就绪时列出 Studio 注册表中的能力及本连接协商结果，无就绪连接时列表为空。空列表表示未知，不等于全部停用；界面不从条目推断具体的版本差异。

能力配置被拒绝与能力未协商启用是两种状态。环境卡片标出配置失败的能力及字段；配置编辑弹窗在对应设置旁显示问题，并说明仍在使用之前的配置。`EnvironmentDTO.configurationProblems` 提供当前 READY 连接的去敏诊断；共享环境摘要不包含这些配置详情。

## 7. 流类型

下表列的是**流类型，不是预先建立的一组流**。类型的所属模块定义开流参数、级别和两个方向的正文；每次实际 `OPEN` 才在指定连接中产生一个流实例。正文使用 §3.1 的读写器，“→”指开流方发往接收方，“←”指反方向。

| 类型 | 所属 | 开流方 → 接收方 | 级别 | 开流参数 | 正文 |
| --- | --- | --- | --- | --- | --- |
| `control` | 基座 | Daemon → Studio | 0 | 无，身份来自连接认证 | 双向 protobuf 消息：状态、基座配置、升级、授权、打洞信令 |
| `events` | 基座 | 浏览器 → Studio | 1 | 无 | 双向 JSON 消息：订阅、快照、增量、申请连接、打洞信令 |
| `relay` | 基座 | 发起方 → Studio，节点 → 下一跳 | 1 | `RelayOpen`：目标环境与实例 ID；在目标 Daemon 管理连接上为空 | 一条 overlay 连接的双向字节（§3.5） |
| `rpc` | 基座 | 节点 → 节点 | 1 | 调用名（§9） | → 一条请求消息；← 一条响应消息 |
| `capabilities` | 能力基座 | Studio → Daemon | 0 | 无 | 双向 protobuf 消息：清单协商、能力配置与结果、工具调用、执行与回执、IDE 命令、Local Agent 回合控制 |
| `agent-turn` | `local-agent` | Studio → Daemon | 1 | 回合 ID、执行 ID、流代次与已提交游标 | ← 回合事件消息；→ 游标确认消息 |
| `ide-http` | `ide` | Studio → Daemon，可先经节点间连接 | 1 | `IdeStreamOpen`：`view_id`、`binding_epoch`、`method`、`path_and_query`、`headers`，可选字段见下文 | → 请求体字节；← 一条 `IdeStreamResponse`（状态码与响应头），之后是响应体字节 |
| `ide-data` | `ide` | 浏览器 → Daemon | 1 | `EndToEndOpen` 的 `params` 为 `IdeDataOpen{reconnection_token,reconnect}` | → 和 ← 均为同一条 VS Code 数据连接的原始字节 |
| `file` | `file` | 浏览器或 Daemon → Daemon | 2 | `EndToEndOpen` 的 `params` 为 `FileOpen{mode,name,media_type,size,sha256}` | 上传 → 文件字节，← 最终 `FileReply`；读取 ← 文件字节；查询上传状态 → 仅 FIN，← 最终 `FileReply` |
| `exec` | `exec` | Daemon → Daemon | 2 | `EndToEndOpen` 的 `params` 为 `ExecOpen`，其中 `start` 为 `ExecStart{workdir,argv,stdin}` | 双向 `ExecPacket`：→ `renew` 续租；← `stdout`、`stderr` 与 `outcome` |

- **端到端开流。** `file`、`exec`、`ide-data` 的开流参数都是 `EndToEndOpen{reference, binding_epoch, params}`。`EndToEndOpen.reference` 是流授权引用：`file` 和 `exec` 用操作 ID，`ide-data` 用视图 ID 并校验 `binding_epoch`。`exec` 的标准输入随 `start` 一次发送，正文中的每个 `ExecPacket` 前有 4 字节大端长度。
- **文件传输。** `mode` 为 `upload`、`read` 或 `status`。只有上传携带 `size` 和小写十六进制 `sha256`，`name` 和 `media_type` 仅用于 Temp 上传。`OPEN_ACK` 携带 `FileReply{status,receipt_id,size,sha256}`。`SEND` 要求发送文件后以 FIN 结束，`READ` 表示接收文件，`RESULT` 表示开流方只发 FIN、不发文件。`SEND` 和 `RESULT` 的最终回复是一条带长度前缀的 `FileReply`，随后是 FIN。
- **IDE HTTP。** `IdeStreamOpen` 的 `content_length` 在请求体长度已知时填写，0 表示没有请求体，缺省表示长度未知。只有网关校验通过的文档请求才携带 `studio_origin` 和 `static_base`，两者由网关设置，不取自浏览器请求头。`OPEN_ACK` 为空，HTTP 响应从 `IdeStreamResponse` 开始。

Studio 以 `RelayOpen` 的目标实例路由，最多跨一个节点；实例更换时拒绝 `relay`（`RST(REFUSED_STREAM)` / `TARGET_CHANGED`）。`env cp`、`env exec` 与浏览器上传不会跨实例继续原操作：这个拒绝表示未启动，可由用户重新发起。已有流断开不能据此推断未启动，应按原操作回执对账。

新增流类型由所属能力登记开流参数、级别和两个方向的正文格式；Mux 不解析参数和正文。

## 8. IDE 能力

```mermaid
flowchart TB
    IF["浏览器 · IDE 独立 Origin<br/>iframe 内的 VS Code 工作台"]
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

- **静态资源。** Studio 共享的是工作台核心：`out/`、`resources/` 与工作台在浏览器中加载的 `node_modules/` 包；扩展随宿主平台不同，属于宿主文件资源。`npm --prefix frontend run stage:ide-static`（Studio 打包时自动执行）下载 [`daemon/runtime-manifest.json`](../daemon/runtime-manifest.json) 固定版本的五个平台归档并校验 SHA-256，逐文件比较核心资源，任何文件不同即构建失败；通过后发布在 `/ide-static/<code-server 版本>/` 下，响应 `Cache-Control: public, max-age=31536000, immutable`。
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

- IDE iframe 使用与 Studio 分离的 IDE Origin。受管工作台使用父页面提供的 `webSocketFactory`，不使用 VSDA 认证。VS Code 每次需要数据连接时，iframe 向 Studio 页面申请一个 `MessagePort`；Studio 页面在本标签页到该 Daemon 的连接上打开 `ide-data` 流并与之对接。iframe 不持有连接或密钥。工作台因此只在 Studio 页面的 IDE 窗格中运行；在顶层直接打开视图地址时没有数据连接，显示“请在 Studio 中打开”。
- 第二个补丁把页面中核心静态资源的地址改为 Studio 的共享路径，由请求头传入并校验。受管视图不注册 code-server 自带的 PWA Service Worker，也不引用动态生成的 `manifest.json`。

### 8.4 视图授权

- 视图绑定是授权表中的一条流授权：主体是打开视图的标签页，引用是视图 ID 与 binding epoch。标签页仍持有视图、用户仍能使用该环境时，Studio 随每 60 秒的确认续期；确认失权时立即撤销。
- 绑定被撤销或到期时，Daemon 中止它的 `ide-data` 流，视图按 [IDE](modules/ide.md) 的到期回收规则处理。视图身份、binding epoch、`VIEW_IN_USE` 与安全回收规则不变。

### 8.5 路线切换与断线

- 首次从 `Idle` 或 `Connecting` 进入 `Relay` 时不关闭任何流。稳定路线在 `Relay` 与 `P2P` 之间切换时，浏览器关闭该 Daemon 连接上仍走另一条路线的所有 `ide-data` 流。
- 受管工作台的持久连接使用 `reconnectionToken` 续接，经父页面在新路线上重开 `ide-data`。超过续接期限后需重新打开窗口。若 socket 在 remote-agent 初次握手期间关闭，受管 code-server 拒绝本次握手，工作台按初次连接流程重试，含首次在内最多尝试 5 次。

### 8.6 版本匹配

- ide 能力在协商时附带 code-server 版本。IDE 能打开的条件是：ide 能力版本相同，并且 code-server 版本等于 Studio 内置工作台的版本。VS Code 握手会拒绝版本不同的客户端，所以 Studio 在协商时就判断。
- 条件不满足只影响 IDE。IDE 窗格提示能力不可用，有升级权限时提供升级入口。升级后重新协商，确认 IDE 可用才打开窗格。

### 8.7 部署模式

| 部署 | 工作台与文件 | IDE | P2P |
| --- | --- | --- | --- |
| 可信 `https://` | 可用 | 全部功能 | 网络允许时 |
| 浏览器本机 `http://localhost` | 可用 | 全部功能 | 网络允许时 |
| 受信局域网 `http://<IP>` | 可用 | Webview 与剪贴板读取以外的功能 | 网络允许时 |

局域网 HTTP 下，连接、加密与 IDE 数据都不依赖安全上下文。依赖安全上下文的浏览器接口不可用：Webview 依赖 Service Worker，显示“需要 https 或 localhost”；菜单中的粘贴等剪贴板读取操作不可用。

## 9. 多节点

- **节点间连接。** 两个节点首次需要转接或内部调用时建连，两个方向的流复用这条连接，空闲 60 秒后释放；双方同时建连时按 §3.2 选择同一条。连接用集群 HMAC 认证节点身份，并核对双方 Studio 版本相同，不同则拒绝；承载沿用[多节点内部 TLS](operations/deployment.md#多节点内部-tls)，连接层不加 Noise。
- **三种流。** `relay` 转接 overlay 连接，`ide-http` 转发 IDE 短请求，`rpc` 承载一次请求与响应。`relay` 与 `ide-http` 的 `OPEN` 携带转发元数据；`rpc` 的 `OPEN` 只携带 ASCII 调用名，环境、浏览器连接或载荷等业务目标由具体过程的 JSON 请求指定。接收节点只处理本机持有的目标，其余按 §3.5 规则 3 拒绝。
- **整体升级。** 集群内所有节点必须同版本。升级 Studio 时先停止全部旧节点，再启动新版本节点；不同版本的节点之间建不起节点间连接。

按 [开发与测试](operations/development-and-testing.md) 选择对应的协议、IDE 或多节点验证入口。
