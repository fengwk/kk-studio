# 系统设计

**KK Studio 是分布式 Agent 协作平台**，围绕三个独立角色组织，仓库源码与文档均按这三端直接划分：

- **Client**：面向用户的交互端，负责呈现协作空间、发起操作与对话、接收实时事件，并按需与目标 Environment 建立端到端数据通道。
- **Server**：多节点无状态服务中枢，负责账号认证与个人目录、协作空间、持久化 Agent 执行内核，以及授权裁决与分布式任务调度。
- **Environment**：挂载到平台的执行环境，向 Agent 和用户提供文件系统、命令执行、代码智能（LSP）、原生 Agent 与托管 IDE 能力。

```mermaid
---
title: 系统协作架构
---
block-beta
  columns 3

  space
  Cloud(["☁ Model Provider"]):2

  block:clients["Clients"]
    columns 1
    C1["Client 1"]:::info
    C2["Client 2"]:::info
    C3["Client 3"]:::info
  end

  block:servers["Server 集群"]
    columns 1
    Harness["Builtin Harness"]:::ok
    S1["Server 1"]
    S2["Server 2"]
    S1 --- S2
  end

  block:envs["Environments"]
    columns 1
    LA["Local Agent"]:::ok
    E1["Environment 1"]
    E2["Environment 2"]
    E1 --- E2
  end

  space
  block:storage["数据存储"]
    columns 1
    DB[("状态数据库")]
    Obj[("对象存储")]
  end
  space

  mux["Mux"]:3

  Harness --> Cloud
  LA --> Cloud
  clients <--> servers
  servers <--> envs
  servers --> storage
  mux --> clients
  mux --> envs
```

平台以**状态数据库**作为唯一业务状态来源，以**对象存储**存放不可变二进制文件。跨角色长连接统一复用多路复用通道（[Mux](mux.md)），首载、分页与缺口补齐走请求-响应接口。所有后台任务共用统一持久化任务队列，依靠租约在 Server 节点间容错接管。

## 角色与模块

| 角色 | 核心职责 | 代码入口 | 角色架构文档 |
| --- | --- | --- | --- |
| **Server** | 多节点服务中枢、执行内核与任务调度 | [`server/`](../server/pom.xml) | [Server](server/README.md) |
| **Client** | 用户交互端与端到端数据入口（当前实现为浏览器 Web，目录预留桌面与移动端扩展） | [`client/web/`](../client/web/package.json) | [Client Web](client/web/README.md) |
| **Environment** | 远端工作区能力、原生 Agent 与托管 IDE | [`environment/`](../environment/README.md) | [Environment](environment/README.md) |

## 三端架构总览

### Server

多节点无状态 Java 服务，所有节点运行相同发行产物并通过共享状态数据库与 `/ws/cluster` 对等协作。内部按五层单向向下分层：

- **L5 入口与装配（`web`）**：统一组装各层模块与构建期插件，处理源分流、认证、严格校验、错误映射、静态资源托管与三类长连接接入，以及停机排空。
- **L4 产品应用与插件（`apps/*`、`plugins/*`）**：提供 ChatSpace 协作空间、Canvas 画布、托管 IDE 与构建期可选插件。
- **L3 平台层（`platform/*`）**：不依赖 `apps/*`，提供账号、设置、个人目录、受管环境、对象存储、插件宿主、Harness 平台适配与多节点通信，并定义空间关系 SPI 与空间授权。
- **L2 执行内核（`harness/*`）**：无框架耦合的持久化 Agent 状态机、Builtin 与 Local 双执行驱动、多协议模型接口与环境能力契约。
- **L1 基础共享（`common`、`work`、`schema`、`mux`）**：公共错误与校验模型、持久化任务租约引擎、数据库唯一基线与多路复用线协议实现。

完整五层模块拆分、子模块入口与约束见 [Server 架构](server/README.md)。

### Client

面向用户的无权威状态交互端，不保存上游模型凭据。当前交付浏览器 Web 端（[`client/web/`](../client/web/package.json)），后续桌面端与移动端按同一协议与目录规范平行扩展在 `client/` 下。Web 端内部按四层单向分层：

- **L4 入口（`app`）**：根路由、登录会话门禁、按空间隔离的查询缓存与编译期扩展装配。
- **L3 业务域（`features`）**：协作工作台（空间、对话、画布、环境）与个人目录设置（账号、目录、系统设置、扩展）。
- **L2 运行时（`platform`）**：单连接实时事件与授权通道（`app-events`）、面向 Environment 的端到端多路复用传输（`mux`）、全局弹窗挂载槽（`workbench`）与只读扩展注册表（`extensions`）。
- **L1 共享基础（`shared`）**：服务端生成的接口与协议契约、不引入第三方 UI 组件库的设计系统、冲突处理、快捷键与多语言库。

完整四层结构与工作台设计见 [Client Web 架构](client/web/README.md)。

### Environment

挂载到平台的远端执行环境，通过跨平台单可执行文件 `kk-cli` 交付守护进程与命令行工具（[`environment/`](../environment/README.md)）。内部按四层单向分层：

- **L4 入口（`kk-cli`）**：统一提供守护进程启停与绑定、宿主运维工具、Agent 执行期 CLI 命令与运行期装配。
- **L3 传输路由与宿主能力**：控制与对等流接入路由（`transport`）、托管 IDE 网关（`ide`），以及文件与命令（`coding`）、LSP 池（`lsp`）与宿主 MCP（`hostmcp`）。
- **L2 能力框架与运行时核心**：能力注册与版本协商（`capability`）、会话与调用协调（`runtime`）、原生 Agent 桥接（`localagent`）、受管临时存储（`temp`）、在线升级（`update`）、环境卡片双锁（`card`）、本地配置（`config`）与协议编解码（`protocol`）。
- **L1 基础库**：零内部依赖的底层支撑，涵盖 Mux 加密多路复用、跨平台进程树监管、本机回环 Execution IPC、CLI 参数渲染、文本编码解码与 UUID。

完整四层结构、能力运行机制与命令行参考见 [Environment 架构](environment/README.md)。

## 基础设施选型

系统追求部署简洁、无冗余中间件，所有核心基础设施围绕最小运维成本与强一致恢复能力选型。

### 核心技术选型

| 基础设施 | 当前选型 | 选型理由与职责 |
| --- | --- | --- |
| **状态数据库** | **PostgreSQL** | 唯一业务状态库。凭借 ACID 事务、行锁与约束保障历史树、权限与幂等一致性，同时直接承担持久化任务队列租约调度与实时通知分发，无需额外部署独立消息队列或分布式锁组件。 |
| **对象存储** | **S3 兼容对象存储** | 存放不可变二进制附件、派生图片与画布资产（本地默认 MinIO，生产可接任意 S3 兼容服务）。按内容哈希全局去重，文件读写全程脱离数据库事务，避免大载荷冲击数据库与服务内存。 |
| **长连接与传输** | **Mux + Noise + WebRTC P2P** | Client、Server 与 Environment 间的长连接统一复用自定义多路复用协议（[Mux](mux.md)），单连接按需开流并独立流控；涉及 Environment 的连接全程端到端加密，优先 P2P 直连并在受限时经 Server 中继，具体拓扑、授权与能力协商见 [连接与能力架构](connection-and-capabilities.md)。 |

### 分布式容错原则

- **通知可丢、状态唯一**：异步通知仅作低延迟唤醒提示；监听断开或消息丢失时由周期轮询自动补漏并触发订阅全量同步。
- **节点崩溃租约接管**：后台任务与路由连接均带租约超时，节点异常退出后由其余 Server 节点接管；外部结果不明的调用记录为未确认事实，不盲目重放。
- **滚动发布平滑排空**：停机前停止新任务认领，等待在途执行自然结束并主动释放连接与路由租约。
- **幂等与版本防乱序**：写操作通过幂等键精确重放，异步写回通过租约与版本号校验丢弃过期或迟到结果。
- **端到端断线对账**：Client 断线重连后按游标追帧或回读快照；Environment 同实例重连按本地日志对账不重复执行，异实例接管明确中止旧执行。

## 参考文档

- [项目 README](../README.md)：快速启动与本地运行指南
- [Server 架构](server/README.md)：服务端五层架构、各模块职责边界与下层入口
- [Client Web 架构](client/web/README.md)：浏览器客户端四层架构与工作台设计入口
- [Environment 架构](environment/README.md)：宿主机守护进程四层架构、能力运行与命令行参考入口
- [连接与能力架构](connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力版本协商
- [Mux](mux.md)：三端共用的双向多路复用、Noise IK 加密与三层流控线协议
- [开发者手册](dev/README.md)：开发环境、编码约定、架构门禁、测试 CI 与文档维护规范
- [部署与运行](operations/deployment.md)：构建打包、多阶段容器镜像、生产拓扑与数据库重建
- [Environment Daemon 安装与运行](operations/environment-daemon.md)：宿主机守护进程安装、绑定、更新、恢复与排错
- [Security Policy](../SECURITY.md)：安全漏洞私密披露渠道
