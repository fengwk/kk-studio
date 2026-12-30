# Environment

执行环境（Environment）决定文件读写和命令执行发生在哪台主机上。Studio 用环境卡片保存配置，目标主机上的守护进程（Daemon）主动连接 Server，按服务账号的真实权限操作文件、启动进程，并在受管运行时可用时提供 IDE。

```mermaid
---
title: 宿主能力
---
flowchart TD
  S["Server · 环境卡片与授权"]
  subgraph Host["目标机器"]
    D["Daemon"]:::info
    D -->|"读写"| F["本机文件"]
    D -->|"启动与管理"| P["命令、原生 Agent 与 IDE"]
  end
  S <-->|"注册、授权与调用"| D
```

连接由 Daemon 发起，调用由 Server 下发。要追踪一条命令，先确定服务进程使用哪张卡片，再区分环境是否在线、能力是否启用、当前执行是否获准。

## 环境接入与会话创建

1. **接入主机**。在 Studio 创建卡片，把一次性安装命令复制到目标主机执行。安装器按部署和环境编号定位卡片，绑定后启动服务。目标主机无需为 Daemon 预装 Go、JDK 或 Node。
2. **确认就绪**。Daemon 向 Server 注册、接收基础配置并报告 `READY`。随后双方逐项协商能力；`READY` 不保证每项工具或 IDE 都可用。断线后如何重新注册、哪些操作需要核对结果，见[运行时与宿主能力设计](runtime-and-capabilities.md)。
3. **选择工作目录**。在协作空间新建会话时，选一个可用的 Agent 和已就绪的环境。使用现有目录时，填写该主机上已有目录的绝对路径（cwd）；使用托管工作区时，由 Daemon 为公开对话分支（Thread）准备独立目录。Agent 和环境可由所有者直接共享给当前用户，加入空间本身不授予使用权。

**共享前先核对服务账号**。工作目录只是操作起点，Daemon 不提供文件系统沙箱。共享环境也开放所选宿主 MCP 与技能包的运行能力。获准执行命令的人可访问该账号能访问的其他目录和注入会话的变量。需要隔离时应使用不同的系统账号或容器。

## Daemon 模块分层

从 `kk-cli daemon start CARD` 追到宿主文件或进程，箭头表示允许的向下依赖，不要求逐层调用。包名均相对于 [`environment/internal/`](../../environment/internal/)，命令入口除外。

```mermaid
---
title: 四层架构
---
flowchart TD
  A["L4 · 命令入口与服务装配"] --> B["L3 · 传输路由与宿主能力"]
  B --> C["L2 · 能力协商与运行状态"]
  C --> D["L1 · 通信、进程与基础库"]
```

### L4 · `kk-cli` 入口与装配层

同一个跨平台程序承担三种角色。[命令入口](../../environment/cmd/kk-cli/main.go)按参数分派，参数与退出码见 [kk-cli 命令参考](kk-cli.md)。

| 调用方 | 代码入口 | 职责 |
| --- | --- | --- |
| 管理员或安装器 | `daemon bind` / `daemon check` | 绑定卡片或离线检查；检查成功不代表已连接 |
| 服务管理器 | [`daemon start` → `runCard`](../../environment/cmd/kk-cli/daemon.go) | 独占打开卡片，启动本机进程间通信（IPC），再[装配运行时](../../environment/cmd/kk-cli/production.go) |
| 内置 Agent（Builtin）或本地 Agent（Local）的子进程 | [执行期命令](../../environment/cmd/kk-cli/execution_tools.go) | 通过当前 Daemon 调用本机能力或转发给 Server，不另启守护进程 |

### L3 · 传输路由与宿主能力层

[能力注册入口](../../environment/cmd/kk-cli/production_registration.go)把单次请求的原子工具和具有专用协议的能力分别登记。请求到达后按流类型分发，再交给本机对应的服务：

- **连接与编辑器**：`transport` 处理 Noise IK 握手、控制与能力消息、中继与 WebRTC 对等传输，以及对象存储直传。`ide` 管理受管 code-server 的网关和编辑器视图。
- **工作区与代码引擎**：`coding`（文件读写、检索与命令执行，含 `image` / `keylock` / `search` 子包）、`lsp`（语言服务器协议与共享池）与 `hostmcp`（宿主模型上下文协议服务）。

### L2 · 能力框架与运行时核心

这一层记录当前连接可用的能力、正在运行的调用，以及重连后需要核对的本地状态：

- **能力与会话**：`capability`（能力注册与版本协商）、`runtime`（会话协调、热配置与调用取消/对账）与 `protocol`（生成的 Protobuf 线协议）。
- **托管工作区**：`workspace` 为每个会话维护一个本地 Git 裸仓库，每个公开 Thread 使用独立的工作目录。它按指定版本分叉、记录文件检查点、读取差异和清理托管目录，不决定用户权限，也不替 Agent 合并文件。
- **专用子系统与运维**：`localagent`（监管 [Node 桥接进程](../../environment/localagent-bridge/README.md)、管理回合账本与退出证据）、`skillstore`（校验技能包、替换和清理卡片上的技能）、`temp`（工作区受管临时文件与配额回收）、`update`（受管在线升级）、`card`（环境卡片目录与双锁）与 `config`（本地配置校验与发行版本）。

### L1 · 零内部依赖基础库

`mux` 提供双向多路复用与 Noise IK 加密，`native` 监管进程树和系统资源，`executionipc` 处理 `127.0.0.1` 上的本机调用。`toolcli` 解析命令行参数和输出，`textcodec` 检测并解码文本，`skillset` 负责受限目录扫描与技能元数据解析，`id` 校验业务编号的正十进制表示，`uuid` 生成和校验部署、连接代次及其他非业务标识。

改动能力时，先核对[协议与发行基线](spec.md#发行基线与卡片布局)，再按[开发与跨语言验证](spec.md#开发与跨语言验证)检查生成代码和两端互通。

## 关键架构约束

- **Go 包分层**：L4–L2 可以依赖同层或更低层，下层不得反向依赖上层。L1 不依赖本模块的 `internal` 包，唯一例外是互操作测试命令 `internal/mux/cmd/mux-interop` 对 `internal/mux` 的导入。子包按其 `internal` 一级包归层。仓库检查 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 强制校验这些规则，拒绝未登记的 `internal` 一级包，不检查 `_test.go`。
- **执行身份隔离**：Daemon 只给带执行身份的子进程注入本机调用句柄。句柄不是操作许可；本机服务检查能力状态，Server 复核转发请求的执行身份与资源权限。
- **能力独立**：版本不兼容的能力不启用。单项能力配置校验失败时保留该项旧配置并报告错误，不影响其他能力。
- **授权决策与执行分离**：Server 裁决权限并定期续期授权，Daemon 按本机单调时钟检查授权有效期，放行或中止对等流，开流时不回查 Server。

---

上级：[系统设计](../system-design.md)
