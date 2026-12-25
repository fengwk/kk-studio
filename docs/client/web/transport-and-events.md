# 传输、契约与事件通道

打开工作台后，浏览器用 HTTP 提交修改、按游标续读历史，用 `/ws/client` 订阅快照和变化。传临时附件或操作 IDE 终端时，浏览器还会与执行环境建立加密会话。图中的 Mux 表示一条连接可以同时传多条独立的逻辑流。

```mermaid
---
title: Client Web 通信与契约分层
---
flowchart TD
  Feat["Features 业务域"] --> Http["统一 HTTP 请求器<br>contracts.ts"]
  Feat --> Evt["单连接事件管理器<br>/ws/client · events"]
  Feat --> Mux["端到端 Mux 传输<br>Relay / P2P"]
  Http --> Srv["Studio Server"]
  Evt --> Srv
  Mux --> Env["Environment Daemon"]
```

## HTTP 请求器、生成契约与服务归属

- **统一请求封装**：[`shared/api/client.ts`](../../../client/web/src/shared/api/client.ts) 统一处理请求超时（默认 **60 秒**）、`Accept-Language` 语言头与幂等键，并把服务端 RFC 9457 错误响应转为结构化 `ApiError{status, code, reason, detail, errors}`；收到 `401 NOT_AUTHENTICATED` 时自动弹出锁屏重登。
- **前后端契约单一来源**：[`contracts.ts`](../../../client/web/src/shared/api/generated/contracts.ts)（HTTP 路由与 DTO）和同目录 9 份 Protobuf 生成模块全部从服务端源码自动生成，并由仓库门禁守护不漂移。
- **平台与业务服务分层**：[`shared/api/`](../../../client/web/src/shared/api) 只放平台通用服务（Agent、Harness、交互、任务、资源、技能库、系统上下文、存储与会话过期）。空间、画布、环境、IDE、配置同步与系统设置请求各自留在所属 Feature。时间格式化、IndexedDB、Worker 流式 SHA-256 与错误文案映射集中在 [`shared/lib/`](../../../client/web/src/shared/lib)。

## 单连接事件通道（`/ws/client`）

用户登录后，[`platform/app-events/`](../../../client/web/src/platform/app-events) 建立一条多路复用连接（Mux 层不另加密，HTTPS 部署使用 WSS） `/ws/client?build=<version>`，打开优先级 1 的 `events` 流（4 字节大端长度定界 JSON 帧），按需在同连接打开 `relay` 流：

- **连接状态与重连退避**：状态覆盖 `idle | connecting | ready | backoff | stopped`。握手超时 **15 秒**，连续错过 **3 次**服务端心跳判定失联。退避序列为 `[250, 500, 1000, 2000, 5000, 10000] ms`（叠加 `+0%..+20%` 随机正向抖动），收到 `connected`、网络恢复或页面切回可见时重置退避。
- **确定性关闭处理**：
  - `1012`（服务重启）：以 `0 ms` 定时器立即重连，不计入退避；
  - `4000`（`reason = STUDIO_VERSION_CHANGED`）：停止重连并提示刷新页面加载新版本；
  - `4001`：触发锁屏重登；
  - `1002` / `1008`：协议或策略错误，停止自动重连。
- **9 类资源与单资源故障隔离**：支持 5 类带 UUID 的资源（`thread`、`canvas`、`thread-tree`、`chat-space`、`chat-space-tree`）与 4 类全局提示（`actor-threads`、`interactions`、`environments`、`chat-spaces`）。无法定位资源的坏帧终止连接且不再自动重连；已定位但载荷非法的帧仅报告该资源 `INVALID_EVENT_PAYLOAD`，绝不波及其他窗格或托管 IDE。

## 首次打开与断线恢复

重连后，事件管理器重新订阅仍在使用的资源。订阅确认只说明 Server 已接受订阅，窗格还要按资源核对本地数据：

| 资源 | 内容加载方式 |
| --- | --- |
| [空间目录](../../../client/web/src/features/chat-space/chat-space-tree-query.ts) | 首次直接用 WebSocket 快照，不并发请求 HTTP。重订阅可带 `afterTreeVersion`，只合并与当前版本衔接的增量；缺口无法补齐时重新取快照。基线失败显示失败与重试，重试统一重新订阅（不带旧游标），由服务端再次发送快照或 `snapshot-ref`；重连后收到 `subscribed` 即清除失败提示 |
| 对话分支与执行树 | 分支用 `afterEntryId` 指明已读位置，分支与执行树都可在事件流上请求刷新快照。执行树用 `afterTreeCursor` 衔接增量，不能把空间目录的版本号用作执行树游标 |
| [画布](../../../client/web/src/features/canvas/canvas-version-events.ts) | 事件只提示版本。首次订阅、重连订阅成功、收到更高版本或要求重新同步、出错时，通过 HTTP 核对画布快照，保留本地待确认命令和草稿 |
| 托管 IDE | 用视图身份和已登记的使用意图恢复，不能把重新订阅当成再次开窗 |

分支快照、执行树或空间目录的快照或增量装不进一帧时，Server 只发 `snapshot-ref`，浏览器再通过 HTTP 读取对应内容；快照投影失败时只返回资源级错误 `THREAD_SNAPSHOT_FAILED` 或 `TREE_SNAPSHOT_FAILED`，不终止连接。其他资源的订阅可以继续。

## 端到端 Mux 与临时文件传输

[`client/web/src/platform/mux/`](../../../client/web/src/platform/mux) 负责浏览器与宿主机 Environment 之间的端到端加密传输与临时文件协议，[`platform/app-events/temp-attachments.ts`](../../../client/web/src/platform/app-events/temp-attachments.ts) 组合授权信令与直传连接：

1. **按需申请授权**：浏览器先经 `events` 流发送 `file-grant`，换取绑定标签页内存临时公钥的目标连接授权。
2. **先中继，再尝试直连**：每对端点复用同一条端到端 Noise IK + Mux 会话，先由 Server 中继。允许直连时，后台交换信令尝试切换到 WebRTC P2P；直连断开后回退中继。切换的只有数据，授权、信令和订阅仍经过 Server。
3. **分块校验与路线可见**：临时文件上传与读取均做流式增量 SHA-256 分块校验；环境侧栏与 IDE 窗格标题栏实时展示当前路线（`Idle / Connecting / Relay / P2P`）。

## 测试入口

- **Vitest + jsdom 单测**：由 [`test-setup.ts`](../../../client/web/src/test-setup.ts) 统一清理本地存储、固定中文语言并模拟几何与媒体 API。
- **Playwright 浏览器测试**：位于 [`client/web/browser-tests/`](../../../client/web/browser-tests)，由 [`playwright.config.ts`](../../../client/web/playwright.config.ts) 驱动。

## 系统上下文段落

快照、分页历史及事件中的 SYSTEM `payload.sections` 只包含 `{name, bytes}`，大小按正文 UTF-8 编码计算，对所有者同样不预取正文；基线标识、段落移除与工具增删仍保留。正文按需请求 `GET /api/harness/sessions/{sessionId}/entries/{entryId}/system/{section}`，成功返回 `{text}`。403 表示不是该来源所有者，404 表示会话、Entry 或保存段落不可读取；不可用时不通过其他调试接口绕过授权。归属规则见[平台规格](../../server/platform/l3-harness-platform-spec.md#system-段落读取)。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
