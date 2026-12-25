# Platform Plugin API

[Platform Plugin API](../../server/platform/plugin-api/pom.xml) 规定插件要声明哪些配置和能力，以及插件能向 Server 请求什么。例如，插件可以申请读取当前会话持有的图片，但拿不到存储表或其他用户的凭据。接口模块只依赖 Common 和 Jackson 3，不依赖 Harness、Canvas 或 Platform Runtime。

```mermaid
---
title: 插件接口
---
flowchart TD
  Jar["构建期插件 JAR"] --> Reg["启动期静态注册表"]
  Reg --> Inst["按用户配置生成的插件实例"]
  Inst -->|"提供"| Contrib["工具、画布函数或连接检查"]
  Inst -->|"通过 PluginContext 调用"| Ports["凭据、资源与提示词任务"]
```

## 插件注册、配置与能力交付

SPI 定义位于 [`server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin)：

| 契约 | 用途 | 核心约束 |
| --- | --- | --- |
| **插件定义与静态注册** | 声明插件身份与能力，启动期冻结 | 每个插件声明唯一 `pluginId`、展示名、版本、配置 Schema 与认证方式；可通过 `agentIdFields` 声明引用了个人 Agent 的配置项以接入目录校验和配置同步；启动期按 `pluginId` 升序冻结 classpath 全部插件（重名直接启动失败，无热插拔） |
| **配置 Schema 与代次** | 严格隔离普通配置与敏感凭据 | 复用 Common 的 `InputSchema`，JSON 上限 **64 KiB** UTF-8，拒绝未知字段与重复键；人工更新配置、授权或断开会推进用户级配置 `version`（写入凭据或保留原凭据保存配置时切换 `generation`），常规后台凭据刷新仅递增凭据自身版本并保持原代次与配置版本不变 |
| **认证模式（三选一）** | 覆盖无鉴权、静态密钥与外部授权 | 封闭三态：`None`（无凭据）、`StaticKey`（绑定 Schema 秘密字段）与 `DeepLink`（配合授权回调与可选的后台租约刷新器） |
| **独立插件工具（`PluginTool`）** | 让插件提供 Agent 可调用的同步工具 | 不进入 Harness 内置工具目录，由平台按 `pluginId` 列出与执行；入参含 `(operationId, argumentsJson, sessionId)`，返回 `(contents, error)`。预期的调用失败以 `error=true` 结果返回，正文原样交给模型，因此不得包含凭据；工具调用抛出运行时异常或被中断时，结果标记为未知；Server 记录插件 ID、工具名、操作 ID、异常类型和最多 32 帧代码位置，不记录实参、凭据、异常消息或原因链 |
| **按类型获取扩展** | 让平台不感知具体产品类型 | `PluginInstance.contributions(Class<T>)` 返回配置期冻结的扩展列表（如 `PluginTool`、Canvas Function 适配器），宿主无需导入或理解产品域类型 |

## 插件配置与出站目标

`Plugin.configure(...)` 校验配置并构造实例，不得执行网络 I/O。插件定义提供默认方法 `Set<URI> outboundDestinations(PluginConfig config)`，默认返回空集合；插件以纯函数声明启用配置的出站请求目标，计算结果不得依赖网络、当前节点或运行时状态。目标声明也须接受可移植值，例如 `agentIdFields` 所声明的字段可以是 Agent 名称，不要求预先替换为部署内 UUID。目标字段无效时该方法抛出 `IllegalArgumentException`。

宿主在保存或导入前、事务外调用该方法并解析、检查声明的目标，不连接目标。每次实际出站请求仍要重新解析并检查目标，将连接固定到本次获准的地址；不自动跟随重定向。出站策略收紧后，既有插件实例仍可构建；请求发送时若目标不符合当前策略，宿主拒绝该请求。

能确定请求没有发出时（目标被拒绝或无法解析、连接未建立），宿主抛出 `RequestNotSentException`；其他失败时，远端可能已经处理了请求。插件据此判断能否重试，以及外部任务是否可能已经创建。

## 只读连接检查（`PluginConnectionCheck`）

插件实例可按需声明只读连通性检查（由 `POST /api/me/plugins/{pluginId}/check-connection` 携带 `expectedVersion` 触发，响应强制 `no-store`）：

- **安全边界**：只发一次有界只读请求，不改配置、不自动重试；若远端返回 401/403，立即作废本次使用的凭据快照。
- **三项可证明结果**：只报告结构化状态，绝不回传异常堆栈、远端正文或明文凭据：

| 检查项 | 合法取值 | 判定边界 |
| --- | --- | --- |
| `Reachability` | `REACHABLE` / `UNREACHABLE` / `NOT_CHECKED` / `INDETERMINATE` | 未启用或未发出探测时为 `NOT_CHECKED` |
| `Authentication` | `ACCEPTED` / `REJECTED` / `UNAVAILABLE` / `NOT_CHECKED` | 仅远端明确拒凭据时为 `REJECTED`，本地缺有效凭据时为 `UNAVAILABLE` |
| `BrowserSession` | `UNKNOWN` | 本接口不核验浏览器登录态 |

## 宿主受控端口（`PluginContext`）

插件经 `PluginContext` 使用宿主服务，不直接访问数据库和对象存储。凭据访问绑定当前用户和插件；`resourceGateway`、`promptTasks`、`promptResources` 由部署按需提供。对应接口缺失时，依赖它的调用必须明确失败。`support` 包还提供禁止自动重定向的 HTTP 接口、带总截止时间的响应流和脱敏工具。

- **凭据访问端口**：按当前作用域读取隔离存储的凭据快照或作废已用快照（凭据与普通配置分表隔离、不提供应用层加密保证，接口绝不回显），秘密材料默认隐藏 `toString` 输出。刷新与调用异常明确区分「认证被拒」「未发出续期」与「凭据不可用原因」。
- **资源网关端口**：解析会话资源时校验会话持有并签发短期 HTTPS 下载地址；拉取远端媒体时按媒体类型有界流式暂存，强制执行出站策略且不跟随重定向。
- **Prompt 任务与媒体暂存端口**：允许受信任插件（如画布工作流）基于已接受的操作，以发起人身份提交无 Environment 的 `PLUGIN_TASK` Builtin 回合（支持确定性等待与停止），并将输入字节暂存为受校验上传句柄，不向插件暴露 Harness 内部消息或存储表结构。`await` 先订阅该 Thread 的快照失效通知再读取固定回执，收到变化、畸形通知或监听重连的全量回读信号都会唤醒重读；成功、失败、超时、调用方失活与中断路径都会释放订阅。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
