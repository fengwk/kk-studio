# Environment Daemon

Environment Daemon 是部署在目标宿主机上的跨平台 Go 守护进程（源码 [`daemon/`](../../../daemon/)，唯一可执行文件 `kk-cli`），负责向 Agent 与用户提供真实宿主机文件系统、命令执行、代码智能（LSP）、宿主 MCP、受管临时文件、原生 Agent 与托管 IDE 能力。目标主机无需安装 Go、JDK 或 Node。

```mermaid
---
title: Daemon 四层架构
---
block-beta
  columns 1

  L4["L4 · kk-cli 入口层<br>守护进程 · 绑定 · 运维 · 执行期命令"]:::info

  block:l3["L3 · 宿主能力层"]
    columns 4
    C1["coding"]
    C2["lsp"]
    C3["hostmcp"]
    C4["temp"]
    C5["localagent"]
    C6["ide"]
    C7["native"]
    C8["executionipc"]
  end

  block:l2["L2 · 能力框架"]
    columns 3
    H1["能力注册与协商"]
    H2["连接生命周期"]
    H3["CLI 转发与直传"]
  end

  block:l1["L1 · 基础层"]
    columns 3
    B1["Mux 传输"]:::ok
    B2["线协议编解码"]:::ok
    B3["卡片目录与双锁"]:::ok
    B4["本地配置"]:::ok
    B5["对象存储直传"]:::ok
    B6["受管在线升级"]:::ok
  end

  L4 --> l3
  l3 --> l2
  l2 --> l1
```

## 逐层职责

### L4 · `kk-cli` 入口层

单一跨平台可执行文件，统一提供宿主机常驻守护进程启动、绑定与运维命令，以及注入给 Agent 子进程的执行期命令行工具入口。

### L3 · 宿主能力层

由 8 个彼此解耦的能力与监管引擎组成，按版本独立启停：

- **工作区与代码引擎**：`coding`（文件读写与检索）、`lsp`（语言服务器共享池）、`hostmcp`（宿主 MCP 运行时）与 `temp`（工作区受管临时文件与配额回收）。
- **高级托管与进程监管**：`localagent`（原生 Agent 桥接与本地对账）、`ide`（受管 code-server 网关）、`native`（跨平台进程树监管）与 `executionipc`（子进程本机回环调用边界）。

### L2 · 能力框架层

连接宿主能力引擎与底层传输，负责能力注册、契约版本协商、流分发、热配置应用，以及执行期 CLI 参数的文件直传改写与结果落盘。

上述 L4–L2 的卡片锁机制、Execution IPC、能力装配与各宿主引擎工作原理详述见 [运行时与宿主能力设计](runtime-and-capabilities.md)。

### L1 · 基础层

保障环境卡片隔离与稳定运行：实现自定义多路复用与线协议、按卡片 UUID 隔离的目录与双重文件锁（外层操作锁 + 单卡运行锁）、对象存储签名直传以及支持失败回滚的受管在线升级。

发行基线、目录权限、各能力体积与超时限额、配额参数及跨语言验证命令见 [Daemon 规格契约](spec.md)。

## 关键架构约束

- **单向分层、能力独立**：严格遵循 `L4 → L3 → L2 → L1`；单项能力版本不兼容或配置错误仅停用该项，不影响其余能力。
- **授权决策与执行分离**：Server 裁决权限并定期续期授权，Daemon 依据本机单调时钟本地放行或中止流，开流时不回查 Server。
- **宿主机权限边界**：Daemon 直接继承宿主机服务启动账号的操作系统权限，不提供文件系统沙箱；共享 Environment 即共享该运行账号的访问范围。

---

上级：[系统设计](../../system-design.md)
