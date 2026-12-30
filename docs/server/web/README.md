# Web

[Web](../../../server/web/pom.xml) 是 Server 最外层的网络入口（L5）。浏览器在这里加载工作台、提交请求、订阅变化，宿主机上的 Daemon 也主动连到这里。Web 核验连接身份并把请求送往相应模块；用户能操作哪个空间、能否使用某个环境，由产品和平台模块判断。同一部署的节点共享部署身份；浏览器用它隔离本地状态，Daemon 用它隔离绑定和宿主状态。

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

图中箭头表示接入方向。主站提供业务 API、前端静态资源和浏览器事件入口。独立 IDE 站点只处理编辑器页面及其资源请求。Daemon 用环境身份注册，其他 Server 节点通过内部 HTTPS 地址互联；这两类连接都不借用用户的登录身份。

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

浏览器通过[实时事件网关](client-events.md)订阅资源变化、接收执行输出并申请数据授权。空间目录首连和重连都重新取快照，在线才合并该订阅的增量。Trash 只向空间 Owner 提示回读。执行树可带游标接续，无法接续时重新取快照。

### 临时附件与 IDE 数据传输

[Environment 接入网关](daemon-ingress.md)接收 Daemon 的注册和控制消息。浏览器获准后，临时文件和 IDE 实时数据先经 Server 中继，条件允许时再尝试对等直连（P2P）。中继只转发加密字节，文件上传成功后的回执由 Daemon 另行上报。

## 跨节点转发

假设浏览器连到节点 A，目标环境连到 B。平台根据在线路由租约找到 B，A 通过 `/ws/cluster` 直接联系 B。节点间先校验证书、签名和发布版本，再按需转发内部调用、中继数据或 IDE 请求。B 只把中继数据交给本机连接的目标 Daemon，不转往第三个节点。认证、复用与空闲回收见 [Server 集群互联](cluster-forwarding.md)。

## 启动装配与优雅停机排空

Web 在启动时把产品应用、插件和平台服务组装起来。平台按用户缓存插件实例。业务表写入和事务仍由下层模块负责。停机时先停止领取后台任务，在共同截止时间内等待本机执行结束，移交没有结束的工作并断开 Daemon。超时不代表进程已经退出，如何保留退出证据见[启动装配与停机排空](lifecycle.md)。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
