# Platform

Platform 是 KK Studio 的核心平台层，不依赖 `apps/*`，向下对接 Harness 执行内核与底层基础协议，为上层应用与构建期插件提供账号、个人资产、受管环境、对象存储、Harness 平台适配与多节点通信能力。空间是平台协作范围：Platform 定义空间关系 SPI 并执行空间授权，ChatSpace 实现该 SPI 并负责空间数据存储。

## 三层单向架构

Platform 由 3 个物理子模块构成：[`server/platform/plugin-api`](../../../server/platform/plugin-api/pom.xml)（插件纯 SPI 契约）、[`server/platform/daemon-server`](../../../server/platform/daemon-server/pom.xml)（受管环境连接协议与服务端）与 [`server/platform/runtime`](../../../server/platform/runtime/pom.xml)（平台运行时主体）。

`platform-runtime` 内部按 **L3 → L2 → L1 单向向下依赖**组织，且不依赖 `apps/*`，由 [仓库结构检查](../../../scripts/dev/verify/repository/check.mjs) 守护：

```mermaid
---
title: Platform 三层架构
---
block-beta
  columns 1

  block:plat["Platform"]
    columns 1
    block:l3["L3 · Harness 平台适配与执行协调"]
      columns 4
      H1["Harness 适配"]:::info
      H2["执行协调"]:::info
      H3["人工交互"]:::info
      H4["子任务管理"]:::info
    end
    block:l2["L2 · 7 项独立核心业务域"]
      columns 4
      D1["账号与认证"]
      D2["系统设置"]
      D3["配置同步"]
      D4["个人能力目录"]
      D5["受管环境"]
      D6["对象存储"]
      D7["插件宿主"]
    end
    block:l1["L1 · 6 项基础能力"]
      columns 3
      I1["集群租约与 RPC"]
      I2["领域事件"]
      I3["双通道通知"]
      I4["持久化工具"]
      I5["凭据更新语义"]
      I6["多语言消息"]
    end
  end

  block:lower["下层内核与协议"]
    columns 4
    Harness["Harness"]:::ok
    Work["Work"]:::ok
    Mux["Mux"]:::ok
    Common["Common"]:::ok
  end

  plat --> lower
```

## 各层核心职责详述

### L3 · Harness 平台适配与执行协调

Harness 内核只定义纯状态机（`Session`、`Entry`、`Thread`、`Work`），不接触数据库、外部模型、宿主主机或多节点网络。L3（`harness`、`interaction`、`agenttask`、`orchestration`）把这套纯状态机接到真实运行环境，并负责端到端授权、P2P 信令、单跳中继以及 Temp 发布和归档传输；仅向下依赖 L2、L1 与 Harness 内核：

| 核心能力 | 解决什么问题 | 核心机制 |
| --- | --- | --- |
| **持久化与调度领取** | 让对话历史与后台执行可崩溃恢复、多节点分摊 | 将历史树、命令邮箱、工具调用与退出证据映射到 PostgreSQL，并驱动 Worker 按租约与环境归属校验领取到期任务 |
| **模型与工具网关** | 把抽象回合推进变成真实上游调用与宿主执行 | 模型侧解析目录并物化请求（模型组冷却、流式、压缩与现算计价）；工具侧按策略评估权限并路由到目标 `Environment` 或插件宿主 |
| **执行协调与传输授权** | 协调回合接纳、执行期 CLI、端到端数据传输及授权 | 处理命令接纳、分支/Fork、Session 深删、宿主 CLI 操作（`env`/`session`/`plugin`），并实现浏览器与 Daemon 的连接/流级授权、P2P 信令、单跳中继及 Temp 发布与归档传输 |
| **并发与事件自动停止** | 防止打爆上游/宿主，并异步停止失权运行 | 进程内维护模型与工具并发槽位；在准入与步进点复核权限，同时监听 L1 领域事件在独立短事务中自动停止失权运行 |
| **人工交互、子任务与实时流** | 统一处理阻塞等待、异步委派与低延迟流式追帧 | 投影 `INPUT`/`APPROVAL`/`ENVIRONMENT_WAIT` 待办；管理子代理与插件任务；本地优先推送实时增量，超限载荷经节点 RPC 回拉 |

详述见 [L3 Harness 平台适配与执行协调](l3-harness-platform.md)。

### L2 · 平台核心域

L2（`account`、`settings`、`configsync`、`catalog`、`environment`、`storage`、`pluginhost`）管理 Platform 全部持久化业务对象，域间严格无环。每个核心域只锁本域对象、只写本域数据、提交后发出领域事件，并按功能模块自带轻量的 HTTP 接口：

| 核心域 | 管理实体 | 核心职责 | 关键领域事件 | 详细设计 |
| --- | --- | --- | --- | --- |
| **账号与认证** | `User`、`LoginSession` | 内建用户、角色（`ADMIN` / `USER`）、首次管理员初始化与浏览器 Cookie 会话；停用账号立即吊销全部登录会话 | `UserDisabled` | [账号、系统设置与配置同步](l2-identity-settings.md) |
| **系统设置** | `SystemSetting` | 部署级全局配置（全局代理、出站白名单、默认工具权限规则、STUN、图片预算与实时流参数），按版本快照供各层现读 | `system_settings_changed` | [账号、系统设置与配置同步](l2-identity-settings.md) |
| **配置同步** | 个人与系统设置 YAML | 按依赖关系（Provider → Model → Agent / Environment / Plugin）导出、预检与导入 YAML，凭据留在当前实例不外泄 | 复用各域变更事件 | [账号、系统设置与配置同步](l2-identity-settings.md) |
| **个人能力目录** | `Provider`、`Model`、`Agent` | 个人上游模型源与凭据、单模型与模型组（多档位计价、变体、冷却）、内置/本地智能体与子代理委派边 | `AssetUnavailable(AGENT)`、`AgentDelegationRemoved` | [个人能力目录](l2-catalog.md) |
| **受管环境** | `Environment`（及 `daemon-server`） | 环境卡片、一次性绑定码、在线路由租约与能力协商；实现宿主准备（目录与运行时等）、运行态及更新的节点间查询和路由、环境类 RPC 处理器；管理受管更新，离线直删（有历史引用软删并释放名称），在线拦截并引导卸载 | `AssetUnavailable(ENVIRONMENT)`、`environment_deleted`、`environment_changed` | [受管环境](l2-environment.md) |
| **对象存储** | `Blob`、`Upload` | 全局按内容哈希去重的正式对象存储（S3、媒体探针、模型派生图、墓碑回收）与短周期宿主 Temp 上传回执和归档元数据管理；Temp 文件发布与归档传输由 L3 实现 | — | [对象存储](l2-storage.md) |
| **插件宿主** | `Plugin`（及 `plugin-api`） | 基于纯 SPI 装载构建期插件，按用户隔离配置、凭据代次、租约实例缓存、自动刷新与资源传输端口 | `plugin_changed` | [插件宿主](l2-plugin-host.md) |

### L1 · 集群与通信基础

L1（`cluster`、`events`、`notification`、`persistence`、`secret`、`i18n`）完全不含业务与产品语义，支撑单机与多节点对等集群运行：

| 基础能力 | 解决什么问题 | 核心机制 |
| --- | --- | --- |
| **集群节点租约与 RPC** | 多节点对等部署下定位有状态连接与跨节点调用 | 定期续约 `cluster_node` 并统一续租与回收实时订阅；节点间采用 HTTPS/WSS 证书校验 + HMAC-SHA256 运行有界类型化节点 RPC |
| **领域事件契约** | 跨层异步解耦，彻底消除跨模块反向写锁 | 定义标准访问撤销与账号恢复领域事件，提交后按确定顺序触发各层独立短事务停止任务、清理资源或恢复可逆闹钟 |
| **双通道通知总线** | 多节点低延迟失效与唤醒而不互相阻塞 | 物理隔离高频执行流通道与控制通知通道；事务提交后投递尽力提示，断线或遇缺口统一回读数据库权威状态 |
| **通用基础工具** | 统一异常翻译、密钥更新语义与多语言提示 | 固定 PostgreSQL SQLState 翻译、通用三态凭据更新（`KEEP`/`SET`/`CLEAR`）与按请求 locale 解析的多语言消息服务 |

详述见 [L1 集群与通信基础](l1-cluster-infra.md)。

## 领域实体关系

完整库表结构、主键外键约束与归属边界见 [Platform 数据模型](data-model.md)。

```mermaid
---
title: Platform 领域实体
---
block-beta
  columns 1

  block:acct["账号与认证"]
    columns 2
    User["User"]:::info
    Login["LoginSession"]:::info
  end

  Setting["系统设置：SystemSetting"]:::info

  block:catalog["个人能力目录"]
    columns 3
    Provider["Provider"]
    Model["Model / Group"]
    Agent["Agent"]
  end

  Plugin["插件宿主：Plugin"]
  Env["受管环境：Environment"]

  block:store["对象存储"]
    columns 2
    Blob["Blob"]
    Upload["Upload"]
  end

  Cluster["集群租约：ClusterNode"]:::ok
```

## 核心设计原则

1. **严格三层单向依赖**：遵循 `L3 → L2 → L1` 单向向下依赖，L1/L2 内部严格无环；Platform 不依赖 `apps/*`，由 L2/L3 定义所需的窄 SPI（如资产共享计数、Temp 作用域权限与空间成员关系）。
2. **最短状态路径与事件清理**：账号停用、资产失效、空间撤权各自只锁本域对象并提交本域变更，提交后发出标准访问撤销领域事件；环境续租与排期派发直接核对账号状态，Harness 定期复核活跃执行。事件监听器在独立短事务中停止失权任务与清理资源。
3. **持久数据与运行态分离**：PostgreSQL 保存业务配置、凭据摘要、租约与历史；内存连接句柄、并发槽位与通知提示均为可重建加速层。
4. **控制器与领域逻辑分离**：各核心域就近提供轻量的 HTTP 控制器处理鉴权、参数校验与 DTO 转换，核心规则与事务边界留在领域服务内。

## 参考文档

- [L3 Harness 平台适配与执行协调](l3-harness-platform.md)：Harness 内核与数据库、模型网关、工具路由及实时流的平台适配设计
- [L3 Harness 平台适配规格](l3-harness-platform-spec.md)：L3 平台适配的持久化表、并发限额、实时缓冲与 `/api/harness` 接口契约
- [L2 账号、系统设置与配置同步](l2-identity-settings.md)：账号认证与会话、全局系统设置与出站安全策略、配置同步设计
- [L2 个人能力目录](l2-catalog.md)：个人 Provider、单模型与模型组、Agent 委派与删除降级设计
- [L2 受管环境](l2-environment.md)：Environment 卡片、绑定安装、路由租约与受管更新设计
- [L2 对象存储](l2-storage.md)：全局内容去重 Blob、媒体派生与受管 Temp 归档设计
- [L2 插件宿主](l2-plugin-host.md)：构建期插件装配、用户级配置凭据隔离与租约实例缓存设计
- [L1 集群与通信基础](l1-cluster-infra.md)：集群节点租约、强制 TLS + HMAC 节点 RPC、领域事件与双通道通知总线
- [Platform 数据模型](data-model.md)：Platform 34 张持久化表的分层归属、索引约束与完整字段结构

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
