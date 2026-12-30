# Platform Plugin API

开发 Server 插件时，用 [Platform Plugin API](../../server/platform/plugin-api/pom.xml) 的服务提供者接口（SPI）实现 `Plugin`。启动时注册的是定义；按个人配置创建的 `PluginInstance` 才提供工具或连接检查。访问凭据和会话资源要经过宿主提供的 `PluginContext`。例如，插件可以申请读取当前会话持有的图片，但拿不到存储表或其他用户的凭据。接口模块只依赖 Common 和 Jackson 3，不依赖 Harness 或 Platform Runtime。

```mermaid
---
title: 插件接口
---
flowchart TD
  Def[插件定义] -->|注册| Reg[启动期注册表]
  Reg -->|按标识查找| Build[配置实例]
  Context[个人配置与宿主端口] --> Build
  Build --> Inst[实例能力]
  Inst --> Direct[直接工具]
  Inst --> MCP[个人服务]
  Inst --> Check[连接检查]
```

## 插件注册、配置与能力交付

直接工具（Direct Tool）与个人模型上下文协议（MCP）服务使用同一工具接口，注册位置决定调用入口。接口源码位于 [`server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin)：

| 契约 | 用途 | 核心约束 |
| --- | --- | --- |
| **插件定义与静态注册** | 声明插件身份与能力，启动期冻结 | `pluginId` 匹配 `[a-z0-9]+(?:[.-][a-z0-9]+)*`，最多 64 字符。展示名、版本非空白且无首尾空白，分别最多 128、64 字符。启动时按 `pluginId` 升序注册，ID 重复则启动失败，不支持热插拔 |
| **配置 Schema 与代次** | 严格隔离普通配置与敏感凭据 | 复用 Common 的 `InputSchema`，JSON 上限 **64 KiB** UTF-8，拒绝未知字段与重复键；保存配置、完成授权、断开并删除已有凭据都会推进个人配置 `version`。保存时写入或保留凭据都会切换 `generation`；后台刷新仅递增凭据自身版本，不改变代次和配置版本 |
| **认证模式（三选一）** | 覆盖无鉴权、静态密钥与交互授权 | `None` 不需要凭据；`StaticKey(secretField, contextFields)` 要求密钥字段已在 `secrets` 声明，适用范围字段须为已声明的普通顶层字段；`Interactive(regions, provider)` 由 `AuthProvider` 处理回调，可提供后台刷新器 |
| **实例能力** | 从配置生成冻结的贡献 | `PluginInstance.capabilities()` 默认返回空列表。顶层 `PluginTool` 是 Direct Tool，供内置 Agent 选用，不属于内置工具集；一个实例最多贡献一个 `PluginMcpServer`，它提供说明和工具列表，服务名固定为 `user:<pluginId>`，其中的工具不作为 Direct Tool 注册。一个插件内两种工具合计不能重名。只读连接检查由顶层 `PluginConnectionCheck` 提供 |

### 同步工具调用

[`PluginTool`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginTool.java) 在 `configure` 时固定定义，每次 `execute(Request)` 同步返回一个 `Result`。

- `Definition`：名称和说明均非空白，`inputSchema` 必填。可选 `fileParameters` 只能指定接收资源 URI 字符串或字符串数组的顶层字段。个人 MCP 一次直传预留 1–32 个不重复的文件参数，每个键一个文件，不能同时在普通实参中提供该键；数组字段收到单元素数组。
- `Request`：`operationId` 非空白，用于关联资源，不保证远端幂等。`argumentsJson` 不为 `null`。`sessionId` 为宿主提供的正整数 `Long`，无会话时为 `null`。
- `Result(contents, error)`：预期失败用 `error=true`，正文会交给模型，不得包含凭据。执行中断或抛出运行时异常不能证明远端未执行，不自动重试。个人 MCP 宿主捕获工具异常时只记录插件 ID、工具名、操作 ID、异常类型和最多 32 帧代码位置，不记录实参、凭据、异常消息或原因链。

`PluginInstance.tools()` 只投影 Direct Tool，`connectionCheck()` 投影第一个检查能力，没有时返回 `Optional.empty()`。`close()` 只释放实例自身创建的资源，不关闭宿主注入的资源。

## 配置解析与出站请求

`Plugin.configurationSchema()` 返回 `PluginConfigSchema(InputSchema valuesSchema, String defaultsJson, Map<String, String> secrets)`，其中 `secrets` 只声明秘密字段名与说明。`resolveValues(String valuesJson)` 要求输入为 JSON 对象，补齐默认值后按 Schema 校验，输入和归一化结果均受字节上限约束。宿主将版本和普通配置封装为 `PluginConfig(long revision, String valuesJson)`。`Plugin.configure(PluginConfig, PluginContext)` 校验配置并构造实例，不得执行网络 I/O。

插件定义提供默认方法 `Set<URI> outboundDestinations(PluginConfig config)`，默认返回空集合；插件以纯函数声明启用配置的出站请求目标，计算结果不得依赖网络、当前节点或运行时状态。目标字段无效时抛出 `IllegalArgumentException`。

宿主在保存或导入前、事务外调用该方法并解析、检查声明的目标，不连接目标。每次实际出站请求仍要重新解析并检查目标，将连接固定到本次获准的地址；不自动跟随重定向。出站策略收紧后，既有插件实例仍可构建；请求发送时若目标不符合当前策略，宿主拒绝该请求。

能确定请求没有发出时（目标被拒绝或无法解析、连接未建立），宿主抛出 `RequestNotSentException`；其他失败时，远端可能已经处理了请求。这不是工具自动重试机制。续期时只有能证明未发送，才能向宿主报告 `PluginRenewalNotSentException`。

### 登录与续期的返回契约

[`PluginCredentialMaterial`](../../server/platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialMaterial.java) 的 `payloadJson` 必须为 JSON 对象，UTF-8 不超过 64 KiB。静态密钥不能携带区域、到期时间或下次刷新时间。交互凭据须与尝试或旧凭据同区域且符合插件声明；若指定到期时间，必须晚于检查时刻。若指定下次刷新时间，必须有到期时间，且下次刷新时间不得早于检查时刻。

认领后的 `AuthProvider.completeLogin` 和后台 `PluginCredentialRefresher.refresh` 对相同返回值有不同处理：

| 插件结果 | 登录尝试 | 后台续期 |
| --- | --- | --- |
| 正常返回可用材料并成功写回 | `SUCCEEDED` | `CONNECTED` |
| 正常返回 `null` 或材料未通过可用性检查 | `UNCERTAIN` | `REFRESH_FAILED` |
| `PluginRenewalNotSentException` | `FAILED` | `REFRESH_FAILED` |
| `PluginAuthRejectedException` | `FAILED` | `REAUTH_REQUIRED` |
| 其他运行时异常，包括无法解析续期回执 | `UNCERTAIN` | `REFRESH_UNCERTAIN` |

登录失败或结果未知时重新登录，不重放已认领回调。续期失败中只有 `REFRESH_FAILED` 安排自动重试：`kk-studio.plugins.refresh.poll-delay` 默认 1 小时，未发送从调用刷新器前计时，正常返回不可用材料从返回后计时。`lease-duration` 默认 2 分钟，两项均须为正。失去租约不能写回，过期租约回收后为 `REFRESH_UNCERTAIN`。

## 个人插件管理接口

[管理接口](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/http/PluginController.java)从浏览器会话取得当前用户，不接受指定其他所有者。`GET /api/me/plugins` 返回已安装插件的 `PluginDTO` 数组，`GET /api/me/plugins/{pluginId}` 返回单个对象。未安装的插件返回 404。带响应体的成功响应使用 `Cache-Control: no-store`。

下表中可空字段无值时省略。**配置版本在 HTTP JSON 中是规范的非负十进制字符串**，包括请求中的 `expectedVersion`。尚无个人配置时，读取默认值和版本 `"1"`。

| 字段 | 内容 |
| --- | --- |
| `pluginId`、`name`、`pluginVersion` | 插件标识、展示名和版本 |
| `authKind` | 无认证时省略；`type=INTERACTIVE` 带 `automaticCallback` 与 `regionCandidates`（0–8 个不重复的区域，匹配 `[A-Za-z0-9_-]{1,64}`，区分大小写），`type=STATIC_KEY` 带 `secretField` |
| `status` | 无认证时为空；否则为 `NOT_CONNECTED`、`CONNECTED`、`REFRESH_FAILED`、`REFRESH_UNCERTAIN` 或 `REAUTH_REQUIRED` |
| `region`、`expiresAt`、`nextRefreshAt`、`lastRefreshedAt`、`lastRefreshError` | 授权区域、到期时间、下次刷新时间、上次刷新时间与脱敏错误，均可空 |
| `configuration` | `PluginConfigurationDTO`：`version` 为配置版本，`valuesJson` 为普通配置 JSON 字符串，`valuesSchema` 和 `defaults` 为字段定义与默认值对象，`secrets` 按字段只返回 `{description, configured}`，`credentialContextFields` 列出决定凭据适用范围的普通字段 |
| `pluginToolNames` | 本节点已应用实例贡献的 Direct Tool 名称，不含个人 MCP 工具，也不表示实际调用授权 |
| `connectionCheckSupported` | 实例是否提供只读连接检查 |
| `appliedVersion`、`applicationError` | 已应用版本与应用错误，均可空 |

`configuration` 表示已保存的配置，工具列表和检查能力取自本节点的实例。实例未能应用或缓存繁忙时，仍返回配置和 `applicationError`，省略 `appliedVersion`，工具列表为空，检查能力为 `false`。

### 保存配置

以下路径以 `/api/me/plugins/{pluginId}` 为前缀。`PUT /configuration` 必填 `expectedVersion` 和 `valuesJson`。例如首次保存 OpenCLI 配置：

```json
{"expectedVersion":"1","valuesJson":"{\"enabled\":false}","secretPatch":{"apiKey":{"operation":"KEEP"}}}
```

- `valuesJson` 是普通配置对象的 JSON **字符串**，未提供的字段按 Schema 补默认值，不与上次配置合并。版本缺失、使用数字版本、未知字段、配置或出站目标校验失败均返回 400。版本过期或校验期间凭据发生变化返回 409，须重新读取。
- 可选 `secretPatch` 只接受已声明的秘密字段。省略按 `KEEP` 处理；`SET` 必须带非空白字符串 `value`（最多 4096 字节 UTF-8），不得有首尾空白或仅由[遮罩占位字符](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/secret/SecretUpdate.java)组成。`KEEP` 和 `CLEAR` 不带值。交互授权只允许 `KEEP`。静态密钥无登录回调、有效期或自动刷新。
- 已有凭据且适用范围变化时，未传 `confirmCredentialReset: true` 返回 409，`reason` 为 `PLUGIN_CREDENTIAL_RESET_CONFIRMATION`。确认后先丢弃原凭据，再应用补丁；`KEEP` 不会把旧值带到新地址。清空全部秘密字段会删除凭据。
- 成功返回更新后的 `PluginDTO`。200 表示本节点已应用，202 表示已保存但尚未应用，应重新查询而非重复提交。

### 授权和断开

1. 仅交互授权插件支持 `POST /auth/prepare`。有候选区域时 `region` 必须精确匹配一项；没有候选时省略。返回 `authAttemptId` 和 HTTPS `loginUrl`。同一用户和插件仅保留最新尝试，期限 10 分钟。
2. 手动回调通过 `POST /auth/complete` 提交原 `authAttemptId` 和非空白 `callbackUrl`（最多 16384 字符）。尝试仍有效但回调校验失败，或句柄格式无效时返回 400。自动回调可直接使用下述浏览器入口。
3. `POST /auth/status` 接收 `authAttemptId`，与 `/auth/complete` 一样返回 200 和 `{status}`。`PENDING` 等待回调，`PROCESSING` 已认领，`SUCCEEDED` 已保存凭据，`FAILED` 是确定失败，`UNCERTAIN` 是无法确认结果，`INACTIVE` 表示查不到当前有效尝试（例如过期、被替换或配置版本已变）。同一尝试不会再次执行换取凭据。完成后重新读取 `PluginDTO`；失败、结果未知或尝试失效时重新发起登录，而非重放回调。
4. `DELETE /auth` 清除本人的授权尝试和凭据，保留普通配置，返回 204。没有配置行时返回 404；已有配置但没有凭据时不推进版本。

**OAuth 授权码接入。** `AuthProvider.callbackUri()` 默认为空（手动回调）。自动回调须声明固定 HTTPS URL，路径为 `/plugin-auth/{pluginId}/callback`，不得带用户信息、查询或片段。SDK 的 `OAuthAuthorizationCodeProvider` 支持固定 HTTPS 授权端点、令牌端点和回调 URI，使用 PKCE S256；公开客户端不带 client secret，机密客户端使用 `client_secret_basic`。宿主生成独立的 `state` 和服务端 verifier；只有验证回调目标和 `state` 并成功认领后才交换授权码。浏览器 `GET` 回调不依赖会话 Cookie，查询长度最多 16384 字符且必须恰有一个 `state` 才会尝试处理；返回 `303 /plugin-auth/return`，不披露尝试是否存在或是否成功。登录结果通过已登录的管理接口查询；回调原文、授权码、verifier 和令牌不得写入日志或由管理接口回显。

## 只读连接检查（`PluginConnectionCheck`）

插件实例可按需声明只读连通性检查（由 `POST /api/me/plugins/{pluginId}/check-connection` 携带 `expectedVersion` 触发，响应强制 `no-store`）：

- **版本与能力**：例如 `{"expectedVersion":"2"}`。缺版本或实例不支持检查返回 400；与本节点已应用版本不符返回 409。实例不可用返回 409，`code=unavailable`，`reason` 为 `PLUGIN_NOT_APPLIED` 或 `PLUGIN_CACHE_BUSY`。
- **安全边界**：至多发一次有界只读请求，不改配置、不自动重试；若远端返回 401/403，立即作废本次使用的凭据快照。
- **两项可证明结果**：200 响应包含 `pluginId`、`appliedVersion`、`checkedAt`、`reachability` 和 `authentication`。HTTP 成功只表示检查已完成，不代表远端可达或认证通过。不得回传异常堆栈、远端正文或明文凭据：

| 检查项 | 合法取值 | 判定边界 |
| --- | --- | --- |
| `Reachability` | `REACHABLE` / `UNREACHABLE` / `NOT_CHECKED` / `INDETERMINATE` | 收到 HTTP 响应为 `REACHABLE`，确认未建立连接为 `UNREACHABLE`，未发起探测为 `NOT_CHECKED`，探测后仍无法判断为 `INDETERMINATE` |
| `Authentication` | `ACCEPTED` / `REJECTED` / `UNAVAILABLE` / `NOT_CHECKED` | 仅远端明确拒凭据时为 `REJECTED`，本地缺有效凭据时为 `UNAVAILABLE` |

## 宿主受控端口（`PluginContext`）

`PluginContext(PluginCredentialAccess, PluginResourceGateway)` 提供凭据与资源访问，插件不直接访问数据库和对象存储。`support` 包还提供禁止自动重定向的 HTTP 接口、带总截止时间的响应流和脱敏工具。

- **凭据访问端口**：按当前用户和插件读取隔离存储的凭据快照或作废已用快照（凭据与普通配置分表隔离、不提供应用层加密保证，接口绝不回显），秘密材料默认隐藏 `toString` 输出。刷新与调用异常明确区分「认证被拒」「未发出续期」与「凭据不可用原因」。
- **资源输入**：须有调用会话。`resource://files/<fileToken>` 中的规范小写 UUID 是文件访问凭据，不是内部 Blob ID，须仍有效；`blob-upload:<uploadId>` 只接受本次调用已校验的上传。宿主核实后签发不含用户信息的短期 HTTPS 地址。不要在日志中记录文件凭据或签名地址。
- **媒体输出**：远端地址必须是带主机、不含用户信息和片段的绝对 HTTPS 地址。按出站策略下载，不跟随重定向。声明长度或实际大小超限、无法确定媒体类型、类型与声明类别不符均拒绝。暂存上传达到 `READY` 后才返回资源引用。
- **资源限额**：`kk-studio.plugins.resource` 下的 `max-bytes` 默认 256 MiB，须大于 0 且不超过 1 GiB。`connect-timeout`、`request-timeout`、`upload-timeout` 默认分别为 5 秒、30 秒、5 分钟。远程下载的 GET（含等待响应头）与复制正文共用一次请求预算。超时后取消在途请求或关闭响应体，不继续上传。

### 暂存与移交

`READY` 只表示上传就绪。插件应在同步调用线程内暂存，在 `contents` 返回资源引用；宿主用线程绑定的[调用范围](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/resource/PluginResourceScope.java)区分已校验的输入和本次暂存的输出。输入上传不能直接当作输出交付。

- [个人 MCP](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/resource/PluginExecutionStorage.java)：执行授权复核通过后，拒绝任何不属于本次暂存的上传引用。结果引用的上传在一个事务内成批移交给会话；下载还要求有效文件授权和 `ACTIVE` 状态的存储对象。
- [直接工具](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/DirectPluginTool.java)：没有直传输入。返回后复核工具选择与访问条件，拒绝 `null` 结果或非本次暂存的上传引用，将通过检查的 `ToolResult` 交给内置 Agent 调用链。拒绝交付不表示远端操作已撤销。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
