# Environment 接入网关

宿主机上的 Daemon 主动连到 Server，不需要浏览器直接访问宿主机。Web 接受 WebSocket 升级，Daemon Server 负责加密会话和注册，平台根据在线路由和业务授权决定哪些请求能送到这个执行环境。连上 WebSocket 不等于环境已可用。

## 接入握手与流复用

排查「已连接但不能调用」时，先看握手停在哪一步。多路复用协议（Mux）就绪和 Daemon 上报业务就绪是两件事。

```mermaid
---
title: 环境接入
---
sequenceDiagram
  participant D as Daemon
  participant S as Server
  D->>S: 请求升级，指定环境
  S->>S: 记录路由代次
  D->>S: 加密握手后提交注册
  S-->>D: 返回路由代次和部署标识
  D->>D: 核对部署绑定
  D->>S: 打开控制流
  S-->>D: 确认开流
  D->>S: READY
  S->>D: 打开能力流
```

[Daemon 拨号端](../../../environment/internal/transport/connection.go)先开控制流，[Server 会话端](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/transport/DaemonMuxSession.java)收到有效 `READY` 才反向开能力流。没有注册确认时查路由代次；已有确认却没有控制流时查部署绑定。

1. **定位环境**。`/ws/daemon` 的 `environmentId` 是规范正十进制环境 ID，只用来查询路由代次，不是身份证明。[升级检查](http-boundary-spec.md#非浏览器-websocket-升级)通过后，Server 在 Noise IK 握手前记下当前代次，注册时若代次已改变则拒绝，避免覆盖已更新的路由。
2. **注册连接**。Mux 握手和认证各限 10 秒。Daemon 在 `AUTH` 中发送 Protobuf `Register`（数值 `environment_id`、UUID `daemon_instance_id`、`token` 和 `protocol_version=2`）。环境须与查询参数一致，不能有未知字段。平台核验绑定时签发的注册令牌及路由代次，成功后登记租约，并在 `AUTH_ACK` 中返回 `route_generation` 和 `deployment_id` 两个 UUID。Daemon 在开控制流前核对部署与本地绑定，发现不符就断开。拒绝注册会关闭连接；暂时无法接纳时返回 `UNAVAILABLE`。
3. **等待就绪**。Mux 就绪后，Server 限时 10 秒接收并确认 `control` 流，开流参数和确认参数都必须为空。`control` 用于心跳、配置和就绪通知，`capabilities` 用于工具调用和事件。对等连接信令须来自已就绪且环境匹配的控制流；业务消息误入控制流会导致协议错误。
4. **按需开流**。托管 IDE 动态页面走 `ide-http`，加密数据中继走 `relay`。它们复用同一条连接，不必为每个请求重新注册。控制会话结束时注销中继并通知平台连接已关闭。执行期 CLI 的请求经能力流按执行上下文交给 Server，而 IDE 编辑器的语言服务在宿主环境中运行，不调用浏览器 HTTP API。

## 单跳零解密中继

- **零解密中继原则**：临时文件和 IDE 实时数据先经 Server 中继，允许时再尝试 P2P，直连断开后回退中继。中继期间，Web 接入浏览器 `/ws/client` 的 `relay` 流，或转发远端 Server 节点送来的单跳 `relay` 流；Platform Runtime L3 按已签发的有效授权路由至本机 `READY` Daemon，并原样转交加密字节。Server 不持有内层会话密钥、绝不解密载荷，也不做二次中继转发。
- **撤销与到期**：权限变更、环境删除或账号停用后，Platform Runtime 根据通知和独立复核结果撤销失效授权。Daemon 收到撤销或本地授权到期时关闭对应流。直连数据不经过 Web，不能依靠关闭中继流撤权。

## 临时附件归档

**写入宿主机不等于取得回执。** 只有未归档空间的成员可以向有权使用的环境申请上传。文件写入宿主机受管临时目录后，Daemon 通过 `capabilities` 流回报 `TEMP_PUBLICATION`。响应按 `requestId` 关联，只有登记成功才带数值 `receiptId`。宿主临时条目 UUID 不作为回执编号，也不能当作正式文件凭据。

**登记时再次查权。** Server 核对连接代次与操作 ID，在登记回执的同一事务内锁定并复核成员、空间、环境和共享资格。已有会话还要核对环境与工作目录。上传期间空间被归档，未完成的回执不再登记。同一环境的同一临时条目重复登记时，[回执服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/temp/TempUploadReceiptService.java)仅在有效回执的登记内容完全相同时返回原编号；内容冲突报 `TEMP_RECEIPT_CONFLICT`，不覆盖记录。

**读取与保存分开判断。** 空间归档不撤销已有附件的读取资格。保存到会话时，Platform Runtime 在写入会话引用前再次核对空间可写、会话所在环境、工作目录和回执归属。保存与下载走[会话临时附件接口](http-boundary-spec.md#会话临时附件)，不依赖浏览器保持上传连接。

## 参考文档

- [Daemon 端点测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/daemon/DaemonWebSocketEndpointTest.java)：Go 端注册、代次变化导致拒绝、能力调用和断线释放
- [临时回执集成测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/storage/TempUploadReceiptPostgresIntegrationTest.java)：并发登记、消费回滚、读取与归档资格
- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
