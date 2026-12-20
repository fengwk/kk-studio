# Web

[Web](../../../server/web/pom.xml) 是 Server 最外层的网络入口（L5）。浏览器在这里加载工作台、提交请求、订阅变化，宿主机上的 Daemon 也主动连到这里。Web 核验连接身份并把请求送往相应模块；用户能操作哪个空间、能否使用某个环境，由产品和平台模块判断。

```mermaid
---
title: 网络入口
---
flowchart TD
  B["浏览器"]:::info
  B -->|"工作台、API、/ws/client"| S["Studio 主站"]
  B -->|"编辑器页面"| I["独立 IDE 站点"]
  S --> W["Server · Web"]:::ok
  I --> W
  D["Daemon"] -->|"/ws/daemon"| W
  N["其他节点"] <-->|"/ws/cluster"| W
```

## 接入层架构

主站提供业务 API、前端静态资源和三类长连接入口。独立 IDE 站点只处理编辑器页面及其资源请求。

```mermaid
---
title: 主站入口
---
block-beta
  columns 1
  block:r1["HTTP 业务接口（/api/**）"]
    columns 4
    R1A["同源校验"]:::info
    R1B["登录与角色校验"]:::info
    R1C["严格 JSON 校验"]:::info
    R1D["统一错误响应"]:::info
  end
  block:r2["前端静态资源"]
    columns 3
    R2A["内嵌 static/ 资源"]:::info
    R2B["前端路由回落"]:::info
    R2C["分层缓存策略"]:::info
  end
  block:r3["浏览器事件网关（/ws/client）"]
    columns 4
    R3A["双通道通知"]
    R3B["订阅与补帧"]
    R3C["发送队列限额"]
    R3D["订阅权限复核"]
  end
  block:r4["执行环境接入（/ws/daemon）"]
    columns 3
    R4A["Noise 握手"]
    R4B["Mux 注册"]
    R4C["控制与能力流"]
    R4D["IDE 代理"]
    R4E["中继数据流"]
  end
  block:r5["集群互联（/ws/cluster）"]
    columns 4
    R5A["TLS 与 HMAC"]
    R5B["节点 RPC"]
    R5C["跨节点中继"]
    R5D["IDE 请求转发"]
  end
  Life["应用装配与停机排空"]:::ok
```

## 工作台传输路径

一次操作可能经过多个入口。打开托管 IDE 时，浏览器先登记视图使用意图，再请求开窗、加载页面，随后通过加密数据流与宿主机交互。

### 页面加载与业务请求

HTTP 请求先按**目标源**（协议、主机和端口）分流。主站从发行包的 `static/` 返回工作台，刷新前端子路由时返回入口页。独立 IDE 源由 IDE 网关处理，从 `ide-static/` 返回 VS Code 核心文件，通过 `ide-http` 向执行环境请求动态页面和扩展。主站不提供这些 IDE 路径。

主站 `/api/**` 按路径进入账号、资产、执行或产品模块。写请求还要检查**发起页面**的 `Origin`，防止其他网站借用登录 Cookie。登录、宿主机安装与绑定各有放行条件，详见 [HTTP 分流与安全校验](http-boundary.md)。浏览器调用的路由与数据类型由服务端生成到 [`contracts.ts`](../../../client/web/src/shared/api/generated/contracts.ts)。

### 事件订阅与授权申请

每个已登录标签页通过 `/ws/client` 建立一条连接。握手检查来源和登录会话，建连后核对构建版本。`events` 流既能送达空间目录的首份快照，也能只通知画布版本变化，让浏览器按需读取内容。

[实时事件网关](client-events.md)按资源复核订阅权限，分别处理高频执行输出和控制通知。每条连接的发送队列都有上限，慢客户端积压过多时结束自己的事件流，重连后按资源恢复。

### 临时附件与 IDE 数据传输

浏览器经 `events` 申请文件授权或登记 IDE 使用意图。获准后，浏览器和执行环境之间的加密数据先经 `relay` 中继，条件允许时再尝试 P2P 直连。浏览器和 Daemon 各自到 Server 的控制连接始终保留，不随数据改道。

[Environment 接入网关](daemon-ingress.md)接收 Daemon 主动发起的 `/ws/daemon` 连接。它用环境注册令牌而非用户 Cookie 认证。注册成功后，平台记录哪台 Server 持有连接，用路由代次区分新旧连接。心跳、能力调用和按需打开的代理流共用这条连接。

## 跨节点转发

假设浏览器连到节点 A，目标环境连到 B。平台根据在线路由租约找到 B，A 通过 `/ws/cluster` 直接联系 B。节点间先校验证书、签名和发布版本，再按需转发内部调用、中继数据或 IDE 请求。B 只把中继数据交给本机连接的目标 Daemon，不再转往第三个节点。认证、复用与空闲回收见 [Server 集群互联](cluster-forwarding.md)。

## 启动装配与优雅停机排空

Web 在启动时把产品应用、插件和平台服务组装起来。平台按用户缓存插件实例。业务表写入和事务仍由下层模块负责。停机时先停止领取后台任务，在共同截止时间内等待本机执行结束、移交可恢复的远端工具并断开 Daemon。超时不代表进程已经退出，如何保留退出证据见[启动装配与停机排空](lifecycle.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
