# Platform Plugin API

`platform-plugin-api` 是插件看到的全部宿主契约：安装身份、配置与认证声明、配置后的运行实例，以及实例对外提供能力的方式。实例通过 `contributions(Class<T>)` 按类型提供能力：独立的 `PluginTool` 由本模块定义；产品域能力则由对应产品模块定义，目前 Canvas 提供 Function adapter。插件工具不属于 Harness Contributor，也不经 Harness 模型工具目录暴露。实例通过作用域上下文使用宿主凭据与资源端口。[Platform](platform.md) 负责宿主实现，[Web](web.md) 负责完整应用装配。

模块只依赖 [Common](common.md) 与 Jackson 3 值模型（见 [`pom.xml`](../../platform/plugin-api/pom.xml)），不依赖 Harness Runtime、Canvas 或任何其它应用模块。插件源码可依赖本模块、Common 与实际使用的产品 SPI（例如 Canvas）；这条边界与模块依赖方向一起由仓库检查 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 校验。

## 公共辅助

`fun.fengwk.kkstudio.platform.plugin.support` 提供插件共享的纯辅助，不引入实例基类。`DeadlineResponseBody` 把发送前冻结的单一截止点延伸到响应体读取，到期关闭底层流，长度不符与底层读取失败使用固定去敏错误。

## 定义与配置实例

[`Plugin`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/Plugin.java) 是安装期定义，由插件 JAR 的 auto-configuration 注册。它声明唯一 [`PluginDescriptor`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginDescriptor.java)（pluginId、展示名、代码版本）、配置 Schema、认证形态，并通过 `configure(config, context)` 构建 [`PluginInstance`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginInstance.java)。

实例通过 `contributions(Class<T>)` 返回指定类型能力的冻结列表；未贡献该类型时为空，读取结果不可变。产品域能力类型属于产品模块（当前只有 Canvas 的 `CanvasFunctionAdapter`），平台只按自己拥有的类型读取，从不解释产品语义。插件工具由 `contributions(PluginTool.class)` 取得，并保持 configure 期声明顺序。实例只关闭自己创建的资源，不关闭注入的共享客户端或宿主端口。插件贡献不另注册为 Spring bean，因此一个定义只产生一份配置实例和能力来源。

[`PluginRegistry`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginRegistry.java) 是当前 classpath 的安装目录：构造期按 `pluginId` 升序冻结全部 `Plugin`，重复身份即启动失败；目录构造完成后不可变，没有运行时安装或刷新入口。

## 独立插件工具

[`PluginTool`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginTool.java) 是不依赖 Harness 的同步工具契约。插件实例通过 `contributions(PluginTool.class)` 返回 configure 期冻结的工具列表；工具名在同一插件内唯一。`PluginTool.Definition(name, description, inputSchema)` 声明名称、描述与通用 `InputSchema`。执行接收 `Request(operationId, argumentsJson, sessionId)`：`operationId` 关联操作资源，`argumentsJson` 是 JSON 文本，宿主提供可信 Session UUID 或 null。`execute` 同步返回 `Result(contents, error, detailsJson)`，预期调用失败通过 `error` 结果表达；调用也可以抛出 `InterruptedException` 响应中断。

宿主通过 [PluginToolService](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/service/PluginToolService.java) 按 plugin ID 列出或执行工具。执行只在当前配置快照的租用期间调用该插件的实例，不跨插件搜索或自动重试。未安装或无工具的插件列出空列表；执行找不到该插件工具时抛出 `NoSuchElementException`。

## 产品域能力

产品域能力由产品模块定义，实例只负责按类型交出 configure 期冻结的列表：`contributions(CanvasFunctionAdapter.class)`
给出本实例的 Canvas Function adapter。哪些能力被接受、如何合并成产品目录、目录校验失败时如何回滚，都由该产品模块决定；平台只把当前快照与已配置插件透传给产品模块，
自身既不 import 也不解释产品类型。Canvas 侧的 SPI 契约、目录冻结与投影见 [Canvas](canvas.md#canvas-function-spi)。

## 配置与认证声明

[`PluginConfigSchema`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginConfigSchema.java) 复用受控 `InputSchema` 类型，普通字段、唯一默认值与秘密字段分离。每层对象拒绝未知字段；只为缺失字段递归补默认，显式 null 不视作缺失，数字和布尔字符串不做容错，用户数组不与默认数组逐项合并。原始、默认和归一化 JSON 均受 64 KiB UTF-8 预算约束，严格拒绝重复键与尾随内容。HTTP 的 `valuesJson` 是 JSON 对象文本字符串；宿主解析时按整数或精确十进制逐值保真，补默认并校验后保存和返回规范文本，不保证空白、指数写法或数字 token 原样往返。`valuesSchema` 和 `defaults` 是 JSON 节点。

[`PluginConfig`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginConfig.java) 承载普通值 JSON 文本和非负配置版本；秘密不进入普通配置。缺少持久配置行时，宿主以 Schema 默认值和版本 1 懒构建实例，不因此创建配置行。配置及凭据属于当前登录用户；普通配置保存、凭据写入或删除都会推进该 owner/plugin 的配置版本，运行时在每次新租用时读取版本并据此构建或复用实例。每个凭据访问 scope 在租用时固定 owner、plugin、配置 revision 与 credential generation；配置保存即使保留凭据也会切换 generation，使旧 scope 后续解析失效。存取见 [Plugin 配置存储](platform.md#plugin-配置存储)。

[`PluginAuthSpec`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginAuthSpec.java) 的封闭形态为 None、StaticKey 和 DeepLink。只有 DeepLink 声明 region 候选并提供 [`PluginAuthHandler`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginAuthHandler.java)；StaticKey 必须引用 Schema 声明的秘密字段。当前 HTTP 交互入口采用 DeepLink。[`PluginCredentialRefresher`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialRefresher.java) 是独立可选能力，宿主只领取实际声明刷新器的插件凭据。

## 连接检查能力

[`PluginConnectionCheck`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginConnectionCheck.java) 是实例的可选能力：`PluginInstance.connectionCheck()` 默认返回 `Optional.empty()`，只有显式声明的实例才提供该入口。`check()` 只执行一次用户显式触发的只读探测，复用本实例已有的作用域认证与有界超时，不修改配置、不会录入或更新凭据、不建立浏览器会话，也不做任何自动重试或后台探测；远端确定性拒绝本次凭据（401/403）时按凭据契约调用 `rejectUsed`。

结果是 [`PluginConnectionCheckResult`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginConnectionCheckResult.java) 的三个封闭维度，只陈述能证明的事实：

| 维度 | 取值 | 语义 |
| --- | --- | --- |
| `Reachability` | `REACHABLE` / `UNREACHABLE` / `NOT_CHECKED` / `INDETERMINATE` | 远端是否确实应答；未启用或未发出请求时为 `NOT_CHECKED` |
| `Authentication` | `ACCEPTED` / `REJECTED` / `UNAVAILABLE` / `NOT_CHECKED` | 只有远端确定性拒绝本次凭据才是 `REJECTED`，只有成功合法响应才是 `ACCEPTED`；`UNAVAILABLE` 仅表示本地没有可用凭据，其它故障一律 `NOT_CHECKED` |
| `BrowserSession` | `UNKNOWN` | 浏览器登录态不由本能力核验 |

实现只把已类型化的失败投影为维度，绝不从异常文本猜分类；未定义的运行时失败与进程级 `Error` 原样上抛，既不降级为维度也不伪装成健康结果。结果不携带异常文本、远端 URI、远端正文或凭据。宿主入口是 `POST /api/me/plugins/{pluginId}/check-connection`，请求体给出 `expectedVersion`，响应只回 `pluginId`、`appliedVersion`、`checkedAt` 与上述三个维度并显式 `no-store`：未安装是 404，实例未声明能力是 400，期望版本与当前已应用版本不一致是 409 `version_conflict`，已安装但本节点尚未应用是 409 `unavailable` 且 reason 为 `PLUGIN_NOT_APPLIED`，检查本身在数据库事务外、一次已应用租用内执行。管理面的 `connectionCheckSupported` 如实投影本节点已应用实例是否声明该能力。

## 凭据契约

[`PluginCredentialMaterial`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialMaterial.java) 是 Plugin 交还的凭据材料（region 路由元数据加 opaque `payloadJson`），`toString` 有意省略秘密载荷；[`PluginCredentialSnapshot`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialSnapshot.java) 是本次调用读取到的凭据快照，携带行版本供调用期按该版本作废（`rejectUsed`）。

[`PluginContext`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginContext.java) 只暴露本插件的 [`PluginCredentialAccess`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/credential/PluginCredentialAccess.java)、可选资源网关与 Prompt 任务/媒体端口。凭据访问没有 pluginId 参数，只能取得本插件快照或作废本次已用凭据；宿主拒绝跨插件快照。

[`PluginCredentialStore`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/credential/PluginCredentialStore.java) 是宿主的凭据读取端口，不通过 Context 交给插件。管理面只看到 [`PluginCredentialProjection`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/credential/PluginCredentialProjection.java)，调用快照不投影到管理面。凭据与普通配置隔离存储，但不提供加密保证；宿主通过版本与租约保护刷新及调用期作废。每次 scope 解析都读取当前凭据行；行缺失或其 owner、plugin、配置 revision、generation 与 scope 固定身份不匹配时，明确抛出凭据不可用异常，不使用缓存快照兜底。同一 generation 下读取当前 version 与 status，因此刷新结果和状态变化对已有 scope 即时生效。

刷新语义由类型化异常区分：[`PluginAuthRejectedException`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginAuthRejectedException.java) 表示服务端确定性拒绝，[`PluginRenewalNotSentException`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginRenewalNotSentException.java) 表示可以证明请求根本没有发出，其它异常都收敛为结果未知；[`PluginCredentialUnavailableException`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialUnavailableException.java) 携带 [`PluginCredentialUnavailableReason`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialUnavailableReason.java) 表达 Tool 侧的确定性不可用。

## 资源端口

[`PluginResourceGateway`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/resource/PluginResourceGateway.java) 是 Plugin 与 Storage 之间唯一的窄接口：`resolveSessionResource` 按本次调用执行上下文中的 sessionId 校验 Session 引用并签发受控短期 HTTPS 下载地址，不查询 Harness 存储；`stageRemoteMedia` 把远端媒体按声明的 [`PluginMediaFamily`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/resource/PluginMediaFamily.java) 有界流式暂存为全局 Blob 上传。授权、HTTPS、共享目的地策略、DNS 地址校验与固定、重定向策略以及 MIME 嗅探均由宿主实现。下载源与预签名 Storage PUT 目标均按解析出的所有地址实施出站策略并固定连接；请求不自动跟随重定向，重定向目标只作策略检查，不被联系或获得原请求凭据。任何不满足约束的输入以 [`PluginResourceUnavailableException`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/resource/PluginResourceUnavailableException.java) 终结。

[`SessionResourceUri`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/resource/SessionResourceUri.java) 定义文件资源 URI 的规范形态 `resource://files/<canonical-uuid>`，提供完整规范形态的解析与格式化；URI 只是指向全局资源的标识，访问仍需由 Session 持有关系或产品归属授权。

## Prompt 任务与媒体端口

[`PluginPromptTasks`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/prompt/PluginPromptTasks.java) 让插件依据已接受的 Canvas Function 操作提交受信 system 文本与有序内容的 Prompt 任务。宿主从持久化操作身份解析 Actor，再按该 Actor 的插件配置所选 Builtin Agent UUID 接受无 Environment 的 USER 回合；`await` 与 `stop` 必须复用同一来源与任务句柄。任务源 Prompt 与固定回执在同一事务接受，确定性任务句柄使重启恢复、停止与终态回执保持作用域一致。

[`PluginPromptResources`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/prompt/PluginPromptResources.java) 提供媒体暂存：`stage` 把插件持有的字节有界暂存为受校验的上传并返回 `StagedResource` 句柄，输入流仍由插件关闭；准备失败且尚未尝试提交时，用 `discard` 放弃句柄。宿主在接受事务内锁定并校验上传身份，为 Session 建立引用后释放上传归属。提交结果不明确时，插件不得推断拒绝并清理或重新提交。

[`PluginPromptContent`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/prompt/PluginPromptContent.java) 是 Prompt 内容的封闭形态：可信文本，或引用已暂存媒体的句柄。端口只使用 JDK 类型，Harness 消息结构、存储上传与 blob 引用都不出现在插件契约里。

---

上级：[系统设计](../system-design.md)。相关文档：[Platform](platform.md)、[Canvas](canvas.md)、[Harness Runtime](harness-runtime.md)、[Web](web.md)。
