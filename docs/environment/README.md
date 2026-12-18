# Environment

Environment 是部署在目标宿主机上的跨平台 Go 守护进程与宿主机 CLI（源码根目录 [`environment/`](../../environment/README.md)，唯一可执行文件 `kk-cli`），负责向 Agent 与用户提供真实宿主机文件系统、命令执行、代码智能（LSP）、宿主 MCP、受管临时文件、原生 Agent 与托管 IDE 能力。目标主机无需安装 Go、JDK 或 Node。

```mermaid
---
title: Environment 四层架构
---
block-beta
  columns 1

  L4["L4 · cmd/kk-cli 入口与装配层<br>守护进程 · 绑定 · 运维 · 执行期命令"]:::info

  block:l3["L3 · 传输路由与宿主能力层"]
    columns 5
    C1["ide"]
    C2["transport"]
    C3["coding"]
    C4["hostmcp"]
    C5["lsp"]
  end

  block:l2["L2 · 能力框架与运行时核心"]
    columns 4
    H1["capability"]
    H2["runtime"]
    H3["localagent"]
    H4["temp"]
    H5["update"]
    H6["card"]
    H7["config"]
    H8["protocol"]
  end

  block:l1["L1 · 零内部依赖基础库"]
    columns 3
    B1["mux"]:::ok
    B2["native"]:::ok
    B3["executionipc"]:::ok
    B4["toolcli"]:::ok
    B5["textcodec"]:::ok
    B6["uuid"]:::ok
  end

  L4 --> l3
  l3 --> l2
  l2 --> l1
```

## 逐层职责

### L4 · `kk-cli` 入口与装配层

单一跨平台可执行文件（`cmd/kk-cli`），统一提供宿主机常驻守护进程启动、绑定与运维命令，以及注入给 Agent 子进程的执行期命令行工具入口，并负责在启动期组装各宿主能力与传输会话；完整命令簇与退出码见 [kk-cli 命令参考](kk-cli.md)。

### L3 · 传输路由与宿主能力层

负责长连接接入、流分发与面向宿主机工作区的核心能力引擎：

- **接入与托管 IDE**：`transport`（Noise IK 控制、能力、中继与 WebRTC 对等传输路由，以及对象存储直传客户端）与 `ide`（受管 code-server 网关与视图生命周期）。
- **工作区与代码引擎**：`coding`（文件读写、检索与命令执行，含 `image` / `keylock` / `search` 子包）、`lsp`（语言服务器共享池）与 `hostmcp`（宿主 MCP 运行时）。

### L2 · 能力框架与运行时核心

向上提供能力契约注册、会话生命周期、原生 Agent 与本地持久状态管理：

- **能力与会话**：`capability`（能力注册与版本协商）、`runtime`（会话协调、热配置与调用取消/对账）与 `protocol`（生成的 Protobuf 线协议）。
- **专用子系统与运维**：`localagent`（原生 Agent 桥接与本地账本）、`temp`（工作区受管临时文件与配额回收）、`update`（受管在线升级）、`card`（环境卡片目录与双锁）与 `config`（本地配置校验与发行版本）。

上述 L4–L2 的卡片锁机制、Execution IPC、能力装配与各宿主引擎工作原理详述见 [运行时与宿主能力设计](runtime-and-capabilities.md)。

### L1 · 零内部依赖基础库

不包含任何跨包内部依赖的底层支撑：`mux`（双向多路复用与 Noise IK 加密）、`native`（跨平台进程树监管与 OS 资源）、`executionipc`（`127.0.0.1` 回环调用边界）、`toolcli`（CLI 参数解析与输出渲染）、`textcodec`（文本编码检测与解码）与 `uuid`（规范 UUID 生成校验）。

发行基线、目录权限、各能力体积与超时限额、配额参数及跨语言验证命令见 [Daemon 规格契约](spec.md)。

## 关键架构约束

- **Go 包分层**：L4–L2 可以依赖同层或更低层，下层不得反向依赖上层。L1 不依赖本模块的 `internal` 包，唯一例外是互操作测试命令 `internal/mux/cmd/mux-interop` 对 `internal/mux` 的导入。子包按其 `internal` 一级包归层。仓库检查 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 强制校验这些规则，拒绝未登记的 `internal` 一级包，不检查 `_test.go`。
- **能力独立**：单项能力版本不兼容或配置错误仅停用该项，不影响其余能力。
- **授权决策与执行分离**：Server 裁决权限并定期续期授权，Daemon 依据本机单调时钟本地放行或中止流，开流时不回查 Server。
- **宿主机权限边界**：Daemon 直接继承宿主机服务启动账号的操作系统权限，不提供文件系统沙箱；共享 Environment 即共享该运行账号的访问范围。

---

上级：[系统设计](../system-design.md)
