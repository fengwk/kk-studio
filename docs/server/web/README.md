# Web

Web 是 Server 的 **L5 网络入口与装配模块**（[`server/web`](../../../server/web/pom.xml)）。它对外提供 5 类网络入口，负责 Servlet、WebSocket 与 MVC 接入、安全校验和跨模块装配；作为唯一同时感知全部产品模块与构建期插件的装配层，负责把整个 Server 组装起来并在停机时安全排空。Daemon 文件授权、节点间环境路由及环境业务处理由 Platform Runtime 实现；其他产品授权由相应模块负责。

```mermaid
---
title: Web 入口架构
---
block-beta
  columns 1

  Origin["前置 HTTP 源分流<br>按 Origin 隔离主站与独立 IDE 源"]:::info

  block:ingress["L5 接入与处理层（主站 5 类独立入口）"]
    columns 1
    block:r1["HTTP 业务接口（/api/**）"]
      columns 4
      R1A["同源校验<br>防 CSRF"]:::info
      R1B["登录与角色校验"]:::info
      R1C["严格 JSON 校验"]:::info
      R1D["统一错误响应"]:::info
    end
    block:r2["Frontend 编译产物托管（主站静态文件）"]
      columns 3
      R2A["内嵌 static/ 托管"]:::info
      R2B["前端子路由回落"]:::info
      R2C["分层缓存策略"]:::info
    end
    block:r3["Client 实时事件网关（/ws/client）"]
      columns 4
      R3A["双通道通知监听"]
      R3B["订阅与增量追帧"]
      R3C["单连接队列背压"]
      R3D["实时权限复核"]
    end
    block:r4["Environment 接入网关（/ws/daemon）"]
      columns 3
      R4A["Noise 握手接入与计时"]
      R4B["Mux 注册帧接入"]
      R4C["控制与能力流复用"]
      R4D["IDE 代理流转发"]
      R4E["中继数据流接入"]
    end
    block:r5["Server 集群互联（/ws/cluster）"]
      columns 4
      R5A["TLS 证书校验<br>与 HMAC 认证"]
      R5B["节点 RPC 通道"]
      R5C["中继数据流跨节点转发"]
      R5D["IDE 跨节点转发"]
    end
  end

  Life["启动装配与优雅停机排空<br>组装 L4 应用 · 插件 · L3–L1 平台与引擎"]:::ok

  Origin --> ingress
  ingress --> Life
```

## 接入与处理层

所有 HTTP 请求进入 Server 后，先在最前置按 Origin（HTTPS 按不同子域名，局域网 IP 或本机 HTTP 按同主机不同端口）完成**主站源与独立 IDE 源分流**：独立 IDE 源请求直接交由 IDE 模块的独立源网关处理，不进入下方主站入口；主站流量再按路径进入以下 5 类独立入口。

### HTTP 业务接口（`/api/**`）

所有前后端数据交互统一标记 `no-store` 禁止缓存，并由四项独立机制保护：

- **同源校验（防跨站 CSRF）**：除宿主机无登录安装脚本与一次性绑定码接口外，所有写操作要求请求 `Origin` 精确等于主站，挡住第三方页面借浏览器 Cookie 发起的跨站请求。
- **登录与角色校验**：校验浏览器登录会话 Cookie 识别当前用户，再按路径归属区分系统管理员（`ADMIN`）接口与普通用户个人接口。
- **严格 JSON 校验**：对公开 JSON 执行单次有界流式解析（上限 32 MiB），拒绝未知字段、重复键与宽松标量强转。
- **统一错误响应**：所有业务异常与边界拒绝统一映射为标准 RFC 9457（`application/problem+json`），不泄露内部堆栈或凭据。

### Frontend 编译产物托管（主站静态文件）

发行版 Fat JAR 在 `BOOT-INF/classes/static/` 中内嵌了 `client/web/` 的编译产物，由 Web 直接在**主站 Origin** 上托管（不经过接口认证与 JSON 解析）：

- **内嵌静态文件托管**：直接从 Fat JAR 内嵌的 `static/` 目录输出主站前端构建产物（不经过接口认证与 JSON 解析）。
- **前端子路由回落**：未命中接口、长连接与探针路径的浏览器子路由统一回落返回 `index.html`。
- **分层缓存策略**：入口页 `index.html` 禁缓存，带内容哈希的 `/assets/**` 长期不可变缓存，防止升级后旧入口页引用已清理的历史资源。
- **与 IDE 静态资源的边界**：发行包同时在独立目录 `BOOT-INF/classes/ide-static/` 内打包了 VS Code 核心静态文件，但运行时**不由 Web 托管**，而是由 IDE 模块的独立源网关在 **独立 IDE Origin** 上直接返回（主站访问直接返回 404）；IDE 动态页面与宿主扩展则代理到目标 Environment。

上述 HTTP 请求分流、主站与 IDE 源隔离、严格校验及错误模型设计见 [HTTP 与安全边界](http-boundary.md)。

### Client 实时事件网关（`/ws/client`）

每个已登录浏览器标签页与 Server 维持一条明文多路复用长连接：

- **双通道通知监听**：将低频控制状态变更（空间、目录树、环境、画布）与高频执行文本流拆到两条独立的数据库 `LISTEN` 连接，避免刷屏阻塞状态通知。
- **订阅与增量追帧**：维护连接级主题订阅集，按游标或版本号做增量追帧，缺口过大时通知客户端回读权威快照。
- **单连接队列背压**：每条连接独立维护先进先出（FIFO）发送队列，慢客户端只重置自身事件流、不影响其余连接。
- **实时权限复核**：空间成员、共享资产或账号权限变动时实时复核活跃订阅，失权立刻移除。

双通道通知、订阅追帧、背压恢复与浏览器端到端授权设计见 [Client 实时事件网关](client-events.md)。

### Environment 接入网关（`/ws/daemon`）

宿主机上的 Environment Daemon 启动后主动连入本入口，Web 负责 WebSocket 接入及 Noise 握手期限计时，Daemon Server 提供协议会话，Platform Runtime 管理环境路由并处理 Daemon 授权与中继：

- **Noise 加密握手**：建连后先完成 Noise IK 端到端加密握手；入口负责握手计时，协议会话核验环境注册令牌与协议版本。
- **注册与路由租约**：注册协议返回新的路由代次，受管环境域登记本节点的在线路由租约。
- **控制与能力流复用**：在单条加密连接上长期复用 `control`（心跳与配置）与 `capabilities`（工具调用与事件）流。
- **IDE 代理流转发**：按需复用传输托管 IDE 动态页面与扩展流量的 `ide-http` 流。
- **中继流接入**：Web 接收浏览器或集群节点转来的 `relay` 流并交给 Platform Runtime；运行时负责授权、路由及转入本机 Daemon 的单跳零解密中继，不解密载荷或二次转发。

接入握手、路由代次与单跳中继设计见 [Environment 接入网关](daemon-ingress.md)。

### Server 集群互联（`/ws/cluster`）

在多节点对等部署下，浏览器连上的 Server 节点不一定正好连着目标 Environment 宿主机。此时两台 Server 按需建立单条双向认证长连接：

- **HTTPS/WSS 证书校验与 HMAC 认证**：强制校验服务端证书的 HTTPS/WSS 配合防重放 HMAC 签名并核对双方发布版本完全一致，全部流结束后空闲自动回收。
- **节点 RPC 通道**：提供承载 Platform Runtime 有界类型化节点间调用的网络通道，环境查询与路由由相应运行时服务处理。
- **中继流跨节点转发**：将浏览器连入节点的 `relay` 流转发至持有目标 Daemon 连接的节点；接收节点再由 Platform Runtime 将流交给本机 Daemon，保持单跳且不解密载荷。
- **IDE 跨节点转发**：把独立 IDE 网关收到的页面与接口请求转发至目标 Daemon 所在节点。

节点认证、三类流契约与转发上限见 [Server 集群互联](cluster-forwarding.md)。

## 启动装配与优雅停机排空

- **统一启动装配**：Web 是全仓唯一同时感知全部 L4 产品应用、构建期插件与 L3–L1 平台内核的模块，负责把下层定义的纯 SPI 与具体实现组装为运行中的 Server，并按用户有界缓存插件实例。
- **滚动发布优雅排空**：停机前先停止认领新后台任务，在单一总截止时间内等待本机在途执行自然结束、移交可重挂的远端工具并通知 Daemon 优雅断开，最后落盘真实退出证据再退出进程。

装配边界、插件缓存与停机排空流程设计见 [启动装配与停机排空](lifecycle.md)。

## 关键架构约束

- **接入与业务处理分层**：Web 负责网络接入、Servlet/WebSocket/MVC、安全校验与跨模块装配；业务规则、数据库表写权、事务边界及授权路由由下层产品和平台模块持有，Web 不直接读写业务表。
- **公开接口契约单一来源**：所有 HTTP 路由与 DTO 由服务端源码自动生成唯一前端契约文件（[`contracts.ts`](../../../client/web/src/shared/api/generated/contracts.ts)），并按路径前缀路由到对应域：
  - 账号与用户：`/api/auth/**`、`/api/users/**`
  - 平台资产、插件与设置：`/api/platform/**`、`/api/me/**`、`/api/daemon/bind`
  - 执行内核：`/api/harness/**`
  - 产品应用：`/api/chat-spaces/**`、`/api/canvas/**`、`/api/ide/**`（以及独立 IDE Origin 下的 `/ide-static/**` 与 `/ide/**`）

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
