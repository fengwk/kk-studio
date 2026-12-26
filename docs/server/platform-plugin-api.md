# Platform Plugin API

[Platform Plugin API](../../server/platform/plugin-api/pom.xml) 规定插件要声明哪些配置和能力，以及插件能向 Server 请求什么。例如，插件可以申请读取当前会话持有的图片，但拿不到存储表或其他用户的凭据。接口模块只依赖 Common 和 Jackson 3，不依赖 Harness 或 Platform Runtime。

```mermaid
---
title: 插件接口
---
flowchart TD
  Jar["构建期插件 JAR"] --> Reg["启动期静态注册表"]
  Reg --> Inst["按用户配置生成的插件实例"]
  Inst -->|"提供"| Tools["工具列表与可选连接检查"]
  Inst -->|"通过 PluginContext 调用"| Ports["凭据与会话资源"]
```

## 插件注册、配置与能力交付

SPI 定义位于 [`server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin)：

| 契约 | 用途 | 核心约束 |
| --- | --- | --- |
| **插件定义与静态注册** | 声明插件身份与能力，启动期冻结 | 每个插件声明唯一 `pluginId`、展示名、版本、配置 Schema 与认证方式；启动期按 `pluginId` 升序冻结 classpath 全部插件（重名直接启动失败，无热插拔） |
| **配置 Schema 与代次** | 严格隔离普通配置与敏感凭据 | 复用 Common 的 `InputSchema`，JSON 上限 **64 KiB** UTF-8，拒绝未知字段与重复键；人工更新配置、授权或断开会推进用户级配置 `version`（写入凭据或保留原凭据保存配置时切换 `generation`），常规后台凭据刷新仅递增凭据自身版本并保持原代次与配置版本不变 |
| **认证模式（三选一）** | 覆盖无鉴权、静态密钥与外部授权 | 封闭三态：`None`（无凭据）、`StaticKey`（绑定 Schema 秘密字段）与 `DeepLink`（配合授权回调与可选的后台租约刷新器） |
| **独立插件工具（`PluginTool`）** | 让插件提供 Agent 可调用的同步工具 | 不进入 Harness 内置工具目录，由平台按 `pluginId` 列出与执行；入参含 `(operationId, argumentsJson, sessionId)`，返回 `(contents, error)`。预期的调用失败以 `error=true` 结果返回，正文原样交给模型，因此不得包含凭据；工具调用抛出运行时异常或被中断时，结果标记为未知；Server 记录插件 ID、工具名、操作 ID、异常类型和最多 32 帧代码位置，不记录实参、凭据、异常消息或原因链 |
| **实例能力** | 按实例列出工具和连接检查 | `PluginInstance.tools()` 返回 `List<PluginTool>`，默认 `List.of()`；`connectionCheck()` 返回 `Optional<PluginConnectionCheck>`，默认空 |

## 配置解析与出站请求

`Plugin.configurationSchema()` 返回 `PluginConfigSchema(InputSchema valuesSchema, String defaultsJson, Map<String, String> secrets)`，其中 `secrets` 只声明秘密字段名与说明。`resolveValues(String valuesJson)` 要求输入为 JSON 对象，补齐默认值后按 Schema 校验，输入和归一化结果均受字节上限约束。宿主将版本和普通配置封装为 `PluginConfig(long revision, String valuesJson)`。`Plugin.configure(PluginConfig, PluginContext)` 校验配置并构造实例，不得执行网络 I/O。

插件定义提供默认方法 `Set<URI> outboundDestinations(PluginConfig config)`，默认返回空集合；插件以纯函数声明启用配置的出站请求目标，计算结果不得依赖网络、当前节点或运行时状态。目标字段无效时抛出 `IllegalArgumentException`。

宿主在保存或导入前、事务外调用该方法并解析、检查声明的目标，不连接目标。每次实际出站请求仍要重新解析并检查目标，将连接固定到本次获准的地址；不自动跟随重定向。出站策略收紧后，既有插件实例仍可构建；请求发送时若目标不符合当前策略，宿主拒绝该请求。

能确定请求没有发出时（目标被拒绝或无法解析、连接未建立），宿主抛出 `RequestNotSentException`；其他失败时，远端可能已经处理了请求。插件据此判断能否重试。

## 个人插件管理接口

`GET /api/me/plugins` 列出本人的插件，`GET /api/me/plugins/{pluginId}` 返回单个 `PluginDTO`。响应使用 `Cache-Control: no-store`。下表中除标明可空的字段外均必填。

| 字段 | 内容 |
| --- | --- |
| `pluginId`、`name`、`pluginVersion` | 插件标识、展示名和版本 |
| `authKind` | 可空；`type=DEEP_LINK` 带 `regionCandidates` 字符串数组（1–8 个不重复的区域，匹配 `[A-Za-z0-9_-]{1,64}`，区分大小写），`type=STATIC_KEY` 带 `secretField` |
| `status` | 无认证时为空；否则为 `NOT_CONNECTED`、`CONNECTED`、`REFRESH_FAILED`、`REFRESH_UNCERTAIN` 或 `REAUTH_REQUIRED` |
| `region`、`expiresAt`、`nextRefreshAt`、`lastRefreshedAt`、`lastRefreshError` | 授权区域、到期时间、下次刷新时间、上次刷新时间与脱敏错误，均可空 |
| `configuration` | `PluginConfigurationDTO`：`version` 为配置版本，`valuesJson` 为普通配置 JSON 字符串，`valuesSchema` 和 `defaults` 为字段定义与默认值对象，`secrets` 按字段只返回 `{description, configured}`，`credentialContextFields` 列出决定凭据适用范围的普通字段 |
| `pluginToolNames` | 工具名列表 |
| `connectionCheckSupported` | 实例是否提供只读连接检查 |
| `appliedVersion`、`applicationError` | 已应用版本与应用错误，均可空 |

以下路径以 `/api/me/plugins/{pluginId}` 为前缀：

- `PUT /configuration` 接收 `expectedVersion`、`valuesJson` 和可选的 `secretPatch`、`confirmCredentialReset`。例如 `{"expectedVersion":0,"valuesJson":"{\"enabled\":false}","secretPatch":{"apiKey":{"operation":"KEEP"}}}`。补丁只允许已声明的秘密字段，省略按 `KEEP` 处理；`SET` 必须带非空白 `value`（最多 4096 字节 UTF-8），`KEEP` 和 `CLEAR` 不带值。已有凭据且适用范围变化时须显式确认重置。接口返回更新后的 `PluginDTO`；应用成功返回 200，配置已保存但应用失败返回 202。
- `POST /auth/prepare` 按深链插件声明的 `region` 准备授权，返回 `authAttemptId` 和 `loginUrl`。`POST /auth/complete` 接收 `authAttemptId` 和 `callbackUrl` 完成授权。`DELETE /auth` 断开授权。

## 只读连接检查（`PluginConnectionCheck`）

插件实例可按需声明只读连通性检查（由 `POST /api/me/plugins/{pluginId}/check-connection` 携带 `expectedVersion` 触发，响应强制 `no-store`）：

- **安全边界**：只发一次有界只读请求，不改配置、不自动重试；若远端返回 401/403，立即作废本次使用的凭据快照。
- **两项可证明结果**：只报告结构化状态，绝不回传异常堆栈、远端正文或明文凭据：

| 检查项 | 合法取值 | 判定边界 |
| --- | --- | --- |
| `Reachability` | `REACHABLE` / `UNREACHABLE` / `NOT_CHECKED` / `INDETERMINATE` | 未启用或未发出探测时为 `NOT_CHECKED` |
| `Authentication` | `ACCEPTED` / `REJECTED` / `UNAVAILABLE` / `NOT_CHECKED` | 仅远端明确拒凭据时为 `REJECTED`，本地缺有效凭据时为 `UNAVAILABLE` |

## 宿主受控端口（`PluginContext`）

`PluginContext(PluginCredentialAccess, PluginResourceGateway)` 提供凭据与资源访问，插件不直接访问数据库和对象存储。`support` 包还提供禁止自动重定向的 HTTP 接口、带总截止时间的响应流和脱敏工具。

- **凭据访问端口**：按当前用户和插件读取隔离存储的凭据快照或作废已用快照（凭据与普通配置分表隔离、不提供应用层加密保证，接口绝不回显），秘密材料默认隐藏 `toString` 输出。刷新与调用异常明确区分「认证被拒」「未发出续期」与「凭据不可用原因」。
- **资源网关端口**：解析会话资源时校验会话持有并签发短期 HTTPS 下载地址；拉取远端媒体时按媒体类型有界流式暂存，强制执行出站策略且不跟随重定向。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
