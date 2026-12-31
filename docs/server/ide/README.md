# IDE

在用户工作台（Workbench）打开 IDE 时，浏览器显示的是执行环境里运行的 code-server。每个 IDE 窗格对应一个独立的 VS Code Workbench，由 Environment Daemon 为其视图维护独立的 `.code-workspace`。同一浏览器标签页可以有多个视图，也可在新标签页直接打开一个新视图；打开同一目录时它们访问的是同一批宿主文件。Server 的 [IDE 模块](../../../server/ide/pom.xml) 负责核验使用权，把请求送到正确的环境和视图。

切换目录和保存文件分别由谁完成？箭头表示请求交给谁处理。Owner 是持有目标环境在线连接的 Server 节点。

```mermaid
---
title: 视图分工
---
flowchart TD
  Frame["编辑器页面"] -->|页面请求| Gateway["独立源网关"]
  Frame -->|消息端口| Page["主站页面"]
  Gateway -->|动态请求| Owner["Server · Owner"]
  Page -->|开窗与控制| Owner
  Owner -->|命令与授权| D["环境 Daemon"]
  Page -->|实时数据| D
  D -->|窗口管理| CS["code-server"]
  D -->|切换目录| Ext["工作台扩展"]
  D -->|草稿与保存| Store["共享文档存储"]
```

## 三类流量分工与独立源网关

[扩展](../../../environment/ide-extension/host-actions.cjs)操作编辑器标签和工作区根目录；[Daemon](../../../environment/internal/ide/document_service.go)核验文档连接，管理共享草稿和保存。即使浏览器能直连 Daemon，开窗、切目录等控制命令仍经过 Server。

编辑器通过独立站点（IDE Origin）嵌入主站，加载和使用时有三条路径：

- **核心静态文件**（`/ide-static/{version}/lib/vscode/**`）：随 [Server 打包](../../../server/web/pom.xml)，任意节点可直接返回，一年内按版本缓存，无需访问宿主机。
- **入口页和动态请求**（`/ide/{envId}/{viewId}/**`）：非 Owner 网关经 `ide-http` 转给 Owner。Owner 处理票据兑换和会话续期，核验视图 Cookie 与访问权后才通过 Daemon 访问本机 code-server。Server 通过 `IdeStreamOpen` 指定 `staticBase`，Daemon 将静态路径 `/ide-static/{version}` 注入入口页。
- **编辑器实时数据**（`ide-data`）：文件读写、终端、语言服务和扩展通信经 `MessagePort` 在 iframe 与主站页面间传递。主站页面与 Daemon 先通过 Server 中继，再尝试点对点直连（P2P）；直连不可用时仍可中继。

## 视图控制、权威快照与安全回收

视图隔离的是窗口状态，不是宿主文件权限。开窗要同时确认用户拥有该环境或获其所有者直接授权、当前浏览器标签页确实在申请使用该视图。加入协作空间（Space）不授予环境使用权。Owner 向浏览器事件连接所在节点核实使用声明。Daemon 是视图状态的权威，Server 缓存快照供复核，不提供用户级窗口清单。浏览器拿当前标签页的视图身份恢复；断线不等于宿主上的视图已关闭。

## 换设备、刷新与找回文件

- **另一台设备看到了同一个窗格**：同一账号同步的是环境和可选目录，不含视图身份。新设备要自行开窗，不能接管原设备的视图。
- **刷新工作台页面**：按保存的布局创建新视图，不沿用原视图的 `viewId`。如果页面没刷新，只是事件连接断开，同一视图可以核对开窗结果或重绑。见[会话隔离与生命周期](session-and-isolation.md)。
- **原视图已回收**：在环境列表选择「恢复备份」，不必重新开窗。主站按当前环境使用权和备份所属账号检查请求，见[视图备份恢复](spec.md#视图备份恢复)。

## 关键架构约束

- **授权分开检查**：主站登录 Cookie 不转发给 code-server。独立源动态请求用视图 Cookie，实时数据另需限时授权（grant）。主站拒绝 `/ide/**` 与 `/ide-static/**` 请求。
- **结果不明时只查状态**：IDE 控制命令不进入 Agent 执行日志，也不自动重放。以 Daemon 快照确认结果。
- **撤权和回收分开处理**：停止访问后，自动回收仍须确认没有未保存改动或已完整备份。无法确认时保留现场。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
