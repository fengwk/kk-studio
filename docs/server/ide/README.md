# IDE

IDE 在独立 IDE Origin 上向用户提供由 Environment Daemon 托管的 code-server 工作台，每个视图拥有独立的受管 `.code-workspace`。模块位于 [`server/apps/ide`](../../../server/apps/ide/pom.xml)，提供视图管理接口、权威快照缓存、独立源 HTTP 网关与多节点转发。

```mermaid
---
title: IDE 请求与数据路径
---
flowchart TD
  Page["Studio 主站页面"]
  Frame["IDE iframe<br>独立 Origin"]
  Gateway["独立源网关<br>apps/ide"]
  Static["Server 本地直出<br>ide-static/ 静态文件"]:::ok
  Owner["Studio Owner"]
  Daemon["Daemon · ide"]
  CS["code-server<br>127.0.0.1"]

  Page -- "/api/ide · ide-use" --> Owner
  Frame -- "/ide-static · /ide/**" --> Gateway
  Gateway -- "/ide-static/**" --> Static
  Gateway -- "ide-http" --> Owner
  Owner <-- "控制 · Grant · ide-http" --> Daemon
  Frame <-->|MessagePort| Page
  Page == "ide-data（P2P / 中继）" ==> Daemon
  Daemon <-- "HTTP / WS" --> CS
```

## 三类流量分工与独立源网关

IDE 的网络流量按来源与性质清晰拆为三类，既保证安全隔离又减少穿透宿主机的静态大文件开销：

- **VS Code 核心静态文件**（`/ide-static/{version}/lib/vscode/**`）：构建期随 Server 发行包打入 `ide-static/`，由独立源网关在任意 Server 节点**本地直接返回**（1 年不可变缓存），不再经 Environment 传输。
- **视图入口页与宿主动态接口**（`/ide/{envId}/{viewId}/**`）：由独立源网关校验视图级会话 Cookie 后，经 `ide-http` 流代理到持有目标 Environment 的 Owner 节点及本机 `code-server`（由 Server 通过 `IdeStreamOpen` 传入 `staticBase` 指向 `/ide-static/{version}`，由 Daemon 注入入口 HTML）。
- **工作台实时数据（`ide-data`）**：文件读写、终端、LSP 与扩展宿主通信由主站页面通过浏览器与 Daemon 之间的端到端通道（优先 P2P、受限时经 Server 单跳中继）传输，并经 `MessagePort` 桥接进独立源 iframe。

独立 Origin 隔离策略、身份模型、开窗使用证明、跨源续期与跨节点转发设计见 [会话隔离与生命周期](session-and-isolation.md)。

## 视图控制、权威快照与安全回收

以 Daemon 上报的单调 `revision` 为权威状态源，在服务端缓存视图快照与用户绑定代次。任意节点收到控制或页面请求时自动路由至当前持有 Environment 在线连接的 Owner 节点，并向浏览器事件节点核验实时使用证明。租约到期或权限撤销时严格按「已证明安全」原则执行回收。

身份限额、控制命令与管理 API，以及结构化错误码、回收撤权与跨节点 RPC 规则见 [IDE 规格契约](spec.md)。

## 关键架构约束

- **强源隔离**：IDE 页面与核心静态文件仅在独立 IDE Origin 上提供，使用视图级会话 Cookie 认证，绝不共享或转发 Studio 主站登录 Cookie；主站 Origin 拒绝所有 `/ide/**` 与 `/ide-static/**` 请求。
- **不重放原则**：IDE 控制命令不进入 Agent 执行日志也不自动重放，状态不明时仅通过权威快照只读对账。
- **已证明安全回收**：自动回收前必须由扩展明确证明无未保存改动或完整脏文件已原子备份落盘，否则保留现场等待后续复查。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
