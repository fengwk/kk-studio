# Server 集群互联

浏览器连到节点 A，执行环境的 Daemon 却连到节点 B 时，浏览器不必改连 B。A 根据平台提供的路由联系 B，通过 `/ws/cluster` 请求 B 处理业务或转发数据。Web 负责接入，节点之间的连接由 Platform Runtime 管理，业务权限仍由各处理模块判断。

以文件中继为例，谁决定数据能否进入 Daemon？

```mermaid
---
title: 单跳中继
---
flowchart TD
  C["浏览器"] --> A["节点 A 查询环境路由"]
  A -->|本机持有| L["A 核验授权与目标"]
  A -->|远端持有| B["节点 B 核验授权与目标"]
  L --> D["当前就绪的 Daemon"]
  B --> D
```

持有连接的节点做最终准入。[入口路由器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/relay/RelayRouter.java)首次遇到目标不可用时可重新查路由：同一 Daemon 实例仍就绪且路由已变化，才按新路由再尝试一次。实例变更返回 `TARGET_CHANGED`，无就绪目标、无路由或路由未变返回 `TARGET_UNAVAILABLE`。这是开流前重新选路，不是接收节点再转一跳。

## 建连认证与自动回收

节点需同时配置 `kk-studio.cluster.internal-url` 和 `kk-studio.cluster.secret` 才参与跨节点路由。浏览器访问主站地址；各节点使用同一部署数据库，通过各自登记的内部 HTTPS 源直连。排查远端环境在线但不可达时，先确认路由持有节点的登记地址可达，再核对 TLS 信任和发行版本。

节点按需连接对方登记的内部 HTTPS 地址。发起方通过 TLS 核验证书，接收方通过集群共享密钥核验请求签名。签名绑定目标节点和包含来源、发行版本的请求路径，防止请求被转用到其他节点；时间戳和一次性随机数用于拒绝重放。双方发行版本必须一致，详见[集群升级规则](http-boundary-spec.md#非浏览器-websocket-升级)。

[节点连接管理器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/NodeMuxConnections.java)让同一对节点双向复用一条连接。已有连接优先；双方同时发起升级时，保留节点 UUID 较小的一方发起的连接。开流等待超时后，即使共享连接随后建立，也不补发该请求。所有流结束并空闲 60 秒后自动关闭，下次需要时重新建连。

## 三类集群流契约

| 流类型 | 用途 | 边界 |
| --- | --- | --- |
| `rpc` | 一次请求和响应，如查询环境、签发授权、申请 IDE 视图 | 按调用分别限制 JSON 大小，不自动重放；超时不能证明对端未执行 |
| `relay` | 转发浏览器与 Daemon 之间的加密字节 | 接收节点按有效授权只接本机当前 `READY` 的 Daemon，不解密内层数据，也不再转给第三个节点 |
| `ide-http` | 流式转发 `/ide/{envId}/{viewId}/**` 动态页面和宿主扩展 | `envId` 是数字业务 ID，`viewId` 是 UUID；不转发主站登录 Cookie；`/ide-static/**` 下的 VS Code 核心文件由各节点直接返回 |

节点间远程过程调用（RPC）按业务分工：

- 受管环境模块处理运行状态、更新、目录浏览、Agent 上下文、Local 运行时与模型查询，以及 Daemon 授权同步、撤销和执行结束通知。
- Platform Runtime 协调文件传输授权与 WebRTC 对等连接（P2P）信令。
- IDE 模块处理视图元数据和使用证明。请求上限为 16 KiB，开窗和切换目录为 32 KiB，准入为 64 KiB；响应上限为 64 KiB。异常视图的列举、读取和删除经 `ide.recovery` 交给持有环境连接的节点，请求上限 16 KiB，响应上限 512 KiB。

### 哪些通知需要跨节点补读？

[空间与个人通知](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/ChatSpaceNotifications.java)走共享 PostgreSQL。各 Web 节点收到 `space_changed` 后按本地订阅重查目录，不经节点 RPC 补发目录增量。`workbench_tabs_changed`、`assets`、`schedules` 按账号通知，节点只向对应用户的订阅发送回读提示。

执行实时通知放不下正文时，接收节点通过 `realtime.payload.fetch` 按分支 ID 和载荷 UUID 向发布节点取回内容，超时为 2 秒。[实时事件总线](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimeBus.java)让同一分支后续通知排队，其他分支不必等待。载荷过期、分支不符或传输失败时只要求该分支重新同步。队列已有 256 项再来通知时，保留正在回取的队首，用一条重新同步提示替代其余积压，再排入新通知。

## 参考文档

- [节点互联集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/cluster/NodeMuxConnectionsJettyTest.java)：并发升级、空闲重拨、超时不重发与本机中继准入
- [Mux](../../mux.md)：集群使用 TLS 内的明文 Mux，按流类型分配优先级与流量窗口

---

上级：[Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
