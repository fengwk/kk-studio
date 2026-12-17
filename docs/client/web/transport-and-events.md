# 传输、契约与事件通道

Client Web 不保存权威业务状态，所有数据都通过三套明确分工的通道进出：**HTTP 统一请求器**处理常规读写与首载，**`/ws/client` 单连接事件通道**接收实时增量推送，**端到端 Mux 会话**直接与宿主机 Environment 传输大文件和托管 IDE 数据。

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
- **平台与业务服务分层**：[`shared/api/`](../../../client/web/src/shared/api) 只放平台通用服务（Agent、Harness、交互、资源、存储与会话过期）。空间、画布、环境、IDE、配置同步与系统设置请求各自留在所属 Feature。时间格式化、IndexedDB、Worker 流式 SHA-256 与错误文案映射集中在 [`shared/lib/`](../../../client/web/src/shared/lib)。

## 单连接事件通道（`/ws/client`）

用户登录后，[`platform/app-events/`](../../../client/web/src/platform/app-events) 建立唯一一条明文多路复用连接 `/ws/client?build=<version>`，打开优先级 1 的 `events` 流（4 字节大端长度定界 JSON 帧），按需在同连接打开 `relay` 流：

- **连接状态与重连退避**：状态覆盖 `idle | connecting | ready | backoff | stopped`。握手超时 **15 秒**，连续错过 **3 次**服务端心跳判定失联。退避序列为 `[250, 500, 1000, 2000, 5000, 10000] ms`（叠加 `+0%..+20%` 随机正向抖动），收到 `connected`、网络恢复或页面切回可见时重置退避。
- **确定性关闭处理**：
  - `1012`（服务重启）：以 `0 ms` 定时器立即重连，不计入退避；
  - `4000`（`reason = STUDIO_VERSION_CHANGED`）：停止重连并提示刷新页面加载新版本；
  - `4001`：触发锁屏重登；
  - `1002` / `1008`：协议或策略错误，停止自动重连。
- **9 类资源与单资源故障隔离**：支持 5 类带 UUID 的资源（`thread`、`canvas`、`thread-tree`、`chat-space`、`chat-space-tree`）与 4 类全局提示（`actor-threads`、`interactions`、`environments`、`chat-spaces`）。无法定位资源的坏帧直接断连重建；已定位但载荷非法的帧仅报告该资源 `INVALID_EVENT_PAYLOAD`，绝不波及其他窗格或托管 IDE。

## 端到端 Mux 与临时文件传输

[`client/web/src/platform/mux/`](../../../client/web/src/platform/mux) 负责浏览器与宿主机 Environment 之间的端到端加密传输与临时文件协议，[`platform/app-events/temp-attachments.ts`](../../../client/web/src/platform/app-events/temp-attachments.ts) 组合授权信令与直传连接：

1. **按需申请授权**：浏览器先经 `events` 流发送 `file-grant`，换取绑定标签页内存临时公钥的目标连接授权。
2. **先中继立即可用、后台升级 P2P**：每对端点复用同一条端到端 Noise IK + Mux 会话，先走 Server 中继确保立即可用，后台异步交换信令升级至 WebRTC P2P 直连；直连断开自动回退中继。
3. **分块校验与路线可见**：临时文件上传与读取均做流式增量 SHA-256 分块校验；环境侧栏与 IDE 窗格标题栏实时展示当前路线（`Idle / Connecting / Relay / P2P`）。

## 测试入口

- **Vitest + jsdom 单测**：由 [`test-setup.ts`](../../../client/web/src/test-setup.ts) 统一清理本地存储、固定中文语言并模拟几何与媒体 API。
- **Playwright 浏览器测试**：位于 [`client/web/browser-tests/`](../../../client/web/browser-tests)，由 [`playwright.config.ts`](../../../client/web/playwright.config.ts) 驱动。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Client Web](README.md) · [系统设计](../../system-design.md)
