# IDE

在工作台打开 IDE 时，浏览器显示的是执行环境里运行的 code-server。空间中每个 IDE 窗格对应一个独立的 VS Code Workbench，由 Environment Daemon 为其视图维护独立的 `.code-workspace`。同一浏览器标签页可以有多个视图，也可在新标签页直接打开一个新视图；打开同一目录时它们访问的是同一批宿主文件。Server 的 [IDE 模块](../../../server/apps/ide/pom.xml) 负责核验使用权，把请求送到正确的环境和视图。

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

图中的 Owner 指持有目标环境在线连接的 Server 节点。主站通过 Server 发起开窗、切目录等控制命令，控制连接不走 P2P。编辑器通过独立站点（IDE Origin）嵌入主站，加载和使用时有三条路径：

- **核心静态文件**（`/ide-static/{version}/lib/vscode/**`）：随 Server 打包，任意节点可直接返回，一年内按版本缓存，无需访问宿主机。
- **入口页和动态请求**（`/ide/{envId}/{viewId}/**`）：非 Owner 网关经 `ide-http` 转给 Owner。Owner 处理票据兑换和会话续期，核验视图 Cookie 与访问权后才通过 Daemon 访问本机 code-server。Server 通过 `IdeStreamOpen` 指定 `staticBase`，Daemon 将静态路径 `/ide-static/{version}` 注入入口页。
- **编辑器实时数据**（`ide-data`）：文件读写、终端、语言服务和扩展通信经 `MessagePort` 在 iframe 与主站页面间传递。主站页面与 Daemon 先通过 Server 中继，再尝试 P2P；直连不可用时仍可中继。

## 视图控制、权威快照与安全回收

视图隔离的是窗口状态，不是宿主文件权限。开窗要同时确认用户可用该环境、当前标签页确实在申请使用该视图。Owner 向浏览器事件连接所在节点核实使用声明。Daemon 是视图状态的权威，Server 缓存快照供复核，不提供用户级窗口清单。浏览器拿当前标签页的视图身份恢复；断线不等于宿主上的视图已关闭。

[会话隔离与生命周期](session-and-isolation.md) 说明如何重连原视图、续期和处理失权。[IDE 规格契约](spec.md) 列出控制命令、管理接口、错误码和跨节点转发规则。

## 关键架构约束

- **授权分开检查**：主站登录 Cookie 不转发给 code-server。独立源动态请求用视图 Cookie，实时数据另需限时授权（grant）。主站拒绝 `/ide/**` 与 `/ide-static/**` 请求。
- **结果不明时只查状态**：IDE 控制命令不进入 Agent 执行日志，也不自动重放。以 Daemon 快照确认结果。
- **撤权和回收分开处理**：停止访问后，自动回收仍须确认没有未保存改动或已完整备份。无法确认时保留现场。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
