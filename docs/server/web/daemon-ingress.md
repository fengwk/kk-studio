# Environment 接入网关

宿主机上的 Environment Daemon 启动后无法被公网直接反连，而是主动向 Server 的 `/ws/daemon` 发起出站长连接。本篇说明 Web 层如何完成 Daemon 加密注册、登记在线路由，并作为浏览器到宿主机的单跳零解密中继终点。

## 接入握手与流复用

- **接入路径与认证**：`/ws/daemon?environmentId=<UUID>`，不走浏览器登录 Cookie，而是使用绑定阶段下发的独立环境注册令牌。
- **加密握手与路由代次**：WebSocket 升级后先执行端到端加密握手（Noise IK），再在 Mux `AUTH` 帧中核验 `REGISTER(environmentId, daemonInstanceId, token, protocolVersion: 7)`。校验通过后返回新的路由代次 `AUTH_ACK(routeGeneration)`（用于区分同环境的新旧连接），并在数据库登记本节点持有该环境的在线路由租约。
- **单连接多流复用**：在同一条加密复用连接上长期维持 `control`（心跳与基础配置）与 `capabilities`（工具调用、能力协商与事件）两类流，并按需复用传输托管 IDE 动态页面的 `ide-http` 流。

## 单跳零解密中继

- **零解密中继原则**：当浏览器与宿主机无法 P2P 直连而走中继传文件或打开 IDE 时，Web 入口按已签发的有效授权，在浏览器 `/ws/client` 的 `relay` 流（或远端 Server 节点转来的单跳 `relay` 流）与本机 `READY` Daemon 之间原样桥接加密字节。Server 不持有内层会话密钥、绝不解密载荷，也不做二次中继转发。
- **失权即断**：一旦发生权限撤销、环境删除或发起人账号停用，网关立即废止对应授权并关闭活动数据流。

## 临时附件归档

- **临时回执登记与归档**：文件上传至宿主机受管临时目录后，由 Daemon 通过 `capabilities` 流回报并登记临时上传回执；Web 层提供受权限校验的归档入口，支持将临时附件正式归档为会话持久对象。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
