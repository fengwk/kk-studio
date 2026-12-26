# Environment 接入网关

宿主机上的 Environment Daemon 启动后主动向 Server 的 `/ws/daemon` 发起出站长连接。本篇说明 Web 如何提供 WebSocket 网络接入；Daemon Server 通过 Mux Noise IK 会话提供注册和控制协议会话，Platform Runtime 负责环境路由、Daemon 业务授权及中继和 Temp 数据传输。

## 接入握手与流复用

- **接入路径与认证**：Web 入口为 `/ws/daemon?environmentId=<UUID>`，不走浏览器登录 Cookie；注册协议使用绑定阶段下发的独立环境注册令牌。
- **加密握手与路由代次**：WebSocket 升级后由 Mux Noise IK 会话为握手与认证阶段各计时 **10 秒**，再由 Daemon Server 协议会话在 Mux `AUTH` 帧中核验 `REGISTER(environmentId, daemonInstanceId, token, protocolVersion: 1)`。校验通过后返回新的路由代次 `AUTH_ACK(routeGeneration)`（用于区分同环境的新旧连接）；L2 受管环境域登记本节点持有该环境的在线路由租约。
- **单连接多流复用**：在同一条加密复用连接上长期维持 `control`（心跳与基础配置）与 `capabilities`（工具调用、能力协商与事件）两类流，并按需复用传输托管 IDE 动态页面的 `ide-http` 流；Web 负责 WebSocket 流接入，具体环境处理由 Daemon Server 与 Platform Runtime 承担。

## 单跳零解密中继

- **零解密中继原则**：临时文件和 IDE 实时数据先经 Server 中继，允许时再尝试 P2P，直连断开后回退中继。中继期间，Web 接入浏览器 `/ws/client` 的 `relay` 流，或转发远端 Server 节点送来的单跳 `relay` 流；Platform Runtime L3 按已签发的有效授权路由至本机 `READY` Daemon，并原样转交加密字节。Server 不持有内层会话密钥、绝不解密载荷，也不做二次中继转发。
- **撤销与到期**：权限变更、环境删除或账号停用后，Platform Runtime 根据通知和独立复核结果撤销失效授权。Daemon 收到撤销或本地授权到期时关闭对应流。直连数据不经过 Web，不能依靠关闭中继流撤权。

## 临时附件归档

- **上传与回执**：只有未归档空间的成员可以向有权使用的环境申请上传。文件写入宿主机受管临时目录后，Daemon 通过 `capabilities` 流回报。Server 核对连接代次与操作 ID，在登记回执的同一事务内锁定并复核成员、空间、环境和共享资格。已有会话还要核对环境与工作目录。上传期间空间被归档，未完成的回执不再登记。
- **读取与保存**：空间归档不撤销已有附件的读取资格。保存到会话时，Platform Runtime 在写入会话引用前再次核对空间可写、会话放置和回执归属。

## 参考文档

- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
