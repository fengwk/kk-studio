# Server 集群互联

多节点对等部署下，浏览器连上的 Server 节点与目标 Environment Daemon 连上的 Server 节点可能是不同机器。此时两台 Server 通过 `/ws/cluster` 按需建立单条加密长连接，承载节点 RPC、单跳中继数据流与托管 IDE 页面转发；RPC 业务由 Platform Runtime 或相应产品模块处理。

## 建连认证与自动回收

- **按需单连复用**：仅当目标环境租约或超大实时载荷位于其他节点时，发起节点经 `wss://<节点地址>/ws/cluster` 建立双向认证多路复用连接。每对节点最多维持一条活跃连接，全部逻辑流结束后空闲 **60 秒**自动关闭回收。
- **强制加密与防重放签名**：传输层强制校验证书的 HTTPS/WSS；握手携带 HMAC-SHA256 签名，覆盖来源节点 UUID、发布版本（要求双方版本完全一致）、目标节点标识、时间戳与一次性 nonce，拒绝重放攻击与跨版本互联。

## 三类集群流契约

| 流类型 | 优先级与上限 | 精确用途与防环约束 |
| --- | --- | --- |
| `rpc` | 单次有界 JSON，不自动重放 | 承载 6 组内部调用：环境查询与受管运维（运行态、受管更新、目录浏览、Agent 上下文与 Local 运行时/模型查询，由 L2 受管环境域处理并路由）、Daemon Grant 同步与吊销（由 L2 受管环境域的节点 RPC 处理器处理）、跨节点文件传输授权与 WebRTC P2P 信令转发（由 Platform Runtime L3 处理）、IDE 视图与使用证明（元数据与证明请求 ≤ **16 KiB**，准入与响应 ≤ **64 KiB**）以及 `realtime.payload.fetch`（超限实时载荷 **2 秒**内按 UUID 回拉） |
| `relay` | 单跳桥接，不解码内层载荷 | 将发往远端节点的浏览器端到端加密字节转接至目标节点；由 Platform Runtime L3 按授权将其路由到本机 `READY` Daemon，接收节点只接本机 Daemon，禁止再次转出 |
| `ide-http` | 优先级 1 流式转发 | 流式转发托管 IDE 动态页面与宿主扩展的 HTTP 请求及响应体（`/ide/{envId}/{viewId}/**`；VS Code 核心静态文件 `/ide-static/**` 由各节点本地直接返回，不走集群转发），全程不转发主站登录 Cookie |

## 参考文档

- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
