# Plugins 模块

[`plugins`](../../plugins/pom.xml) 聚合一组基于平台插件 SPI（见 [Platform Plugin API](platform-plugin-api.md)）实现的独立扩展。
各个插件以独立 Maven 模块构建，由 [`web/pom.xml`](../../web/pom.xml) 的 runtime dependency 决定发行物中包含的集合。
插件在安装期声明身份、受控配置与认证契约，在运行期装配实例，并可提供独立插件工具及 Canvas（图形节点函数）等产品域能力。插件工具不通过 Harness Contributor 注册，也不进入 Harness 模型工具目录。

平台整体的插件发现、持久化与生命周期管理见 [Platform](platform.md#构建期-plugin)。

## 架构与安装模型

每个插件是一个实现了 [`Plugin`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/Plugin.java) 的顶层组件，通过 Spring Boot 的 `AutoConfiguration.imports` 注册。

- **身份声明**：`descriptor()` 返回全局唯一的 `PluginDescriptor(id, name, version)`。
- **受控配置 Schema**：`configurationSchema()` 声明强类型普通配置（`valuesSchema`）、初始默认值 JSON（`defaultsJson`）与受保护秘密定义（`secrets`）。管理 API 的 `valuesJson` 是 JSON 文本字符串；宿主校验、补默认值后保存并返回规范文本，数值逐值保真，不保证原始排版或数字 token。`valuesSchema` 和 `defaults` 作为 JSON 节点返回。秘密绝不以明文回读或导出，管理面仅投影每个秘密字段的 `{description, configured}`。
- **认证规范**：`authenticationSpec()` 声明插件的认证模式，支持 `None`（无认证）、`StaticKey`（静态 API Key / Token，支持声明变更时失效认证代际的上下文关联字段）和 `DeepLink`（OAuth 风格的两阶段认证，支持区域候选）。
- **实例装配**：`configure(config, context)` 根据数据库中经 CAS 校验的当前配置与只读凭据端口装配 `PluginInstance`。实例通过 `contributions(Class<T>)` 按类型提供 configure 期冻结的能力：独立插件工具通过 `contributions(PluginTool.class)` 返回；Canvas 读取 `contributions(CanvasFunctionAdapter.class)` 得到图形节点执行适配器。各类贡献互不依赖，均可为空列表；插件依赖 platform-plugin-api 与 Common，贡献产品域能力的插件另外依赖对应产品 SPI（Canvas 为 `kk-studio-canvas-spi`）。
- **凭据 scope 生命周期**：实例租用时 scope 固定 owner、plugin、配置 revision 与 credential generation。每次凭据解析都会核验当前行；行已删除或身份不符即明确失败，不会以旧快照兜底。同代次 scope 始终读取当前 version 与 status，因此刷新与状态变化即时生效。保存配置即使保留凭据也会换 generation，使旧 scope 后续解析失效。

当前发行物包含四个内置插件：

| 插件 ID | 插件名称 | 认证模式 | PluginTool | Canvas Function Adapter | 领域职责 |
| --- | --- | --- | --- | --- | --- |
| `comfyui` | ComfyUI | StaticKey | 无 | 有 | 驱动 ComfyUI 工作流，提供基于 MiniMax H3 的视频生成节点 |
| `media` | Media | None | 无 | 有 | 提供本地图像裁剪（image.crop）Canvas Function，固定输出 PNG |
| `minimax-mavis` | MiniMax Mavis | DeepLink | 有（15 个独立工具） | 无 | MiniMax Mavis 网关工具集（搜索、多模态理解、语音与媒体生成） |
| `opencli` | OpenCLI | StaticKey | 无 | 有（2 个图形适配器） | 桥接 OpenCLI Hub，提供 ChatGPT 图像生成与即梦视频生成节点 |

## 执行期插件工具

Agent 在持有有效执行句柄时用 `kk-cli plugin list [<plugin>]` 查阅签名，用 `kk-cli plugin call <plugin>.<tool>` 调用。Studio 根据执行记录解析 Actor 与 Session，以 `(ownerUserId, pluginId)` 租用 Actor 自己的实例，持有租约直到调用结束；命令不能指定或读取其他所有者的实例。参数和内联工具结果遵循 [Daemon 的工具命令约定](daemon.md#宿主-mcp-与-studio-插件工具)。字符串与枚举参数的 `@path` 按 UTF-8 文本读取；Schema 声明为文件的其他参数会通过 Studio 授权的签名 PUT 流式上传，并在参数中以当前操作范围的 `resource://files/<id>` 表示，数组参数使用单项列表。资源完整性由 S1 完成状态、大小和 SHA-256 校验。工具返回的授权 staged/session 资源由 Daemon 经签名 GET 校验后原子发布到冻结会话 cwd 下的受管 Temp；输出文件的绝对路径，不包含签名 URL。文件传输调用成功时，Studio 先将结果资源转为 Session 持有，再释放暂存上传；确定失败时直接释放。结果未知时，输入和暂存产出共用 Studio 操作账本的短期保留期。状态查询只读取原调用回执，不再次执行插件或物化结果。

---

## ComfyUI 插件

[`plugins/comfyui`](../../plugins/comfyui/pom.xml) 负责连接外部 ComfyUI 实例，执行图形工作流并将生成结果物化为平台 Blob 资源。

- **类与包**：[`fun.fengwk.kkstudio.plugin.comfyui`](../../plugins/comfyui/src/main/java/fun/fengwk/kkstudio/plugin/comfyui/)，安装定义为 [`ComfyuiPlugin`](../../plugins/comfyui/src/main/java/fun/fengwk/kkstudio/plugin/comfyui/ComfyuiPlugin.java)，自动配置为 [`ComfyuiAutoConfiguration`](../../plugins/comfyui/src/main/java/fun/fengwk/kkstudio/plugin/comfyui/ComfyuiAutoConfiguration.java)。
- **认证契约**：静态密钥认证（`apiKey`），当配置中的 `baseUrl` 或 `authMode`（`NONE` / `BEARER`）发生变化时，旧凭据失效以推进认证代际。
- **配置项**：
  - `enabled`：是否启用 ComfyUI 插件（布尔值，默认 `false`）；
  - `baseUrl`：ComfyUI 服务的 HTTP(S) 地址（默认 `http://127.0.0.1:8188`）；
  - `authMode`：认证头模式（`NONE` 或 `BEARER`，默认 `NONE`）；
  - `connectTimeoutMillis`、`requestTimeoutMillis`、`pollIntervalMillis`、`maxWaitMillis`：连接、请求与轮询超时控制；
  - `promptAgentId`、`promptMaxWaitMillis`：H3 策略使用的个人、零工具 Builtin Agent UUID 与等待超时；Actor 与插件 ID、配置修订及指纹来自已接受的 Canvas Function Run。宿主只接受与该绑定精确匹配的 Actor 配置行或默认配置，并通过插件声明的 Agent 字段核对 UUID；当前配置（含默认配置）无法匹配绑定、修订或指纹漂移、UUID 未声明时均拒绝提示任务。提示任务不绑定 Environment。配置同步文件使用 Agent 名称，导入时映射为目标所有者的 UUID；
  - `workflows`：受控 ComfyUI 工作流定义列表，默认包含内置的 MiniMax H3 视频生成工作流。
- **内置 H3 视频生成**：
  - 内置工作流模板：[`minimax-h3-ref2va-workflow.json`](../../plugins/comfyui/src/main/resources/fun/fengwk/kkstudio/plugin/comfyui/minimax-h3-ref2va-workflow.json)，基于 MiniMax H3 架构实现参考图加音频生成视频；
  - 执行流程：由 [`ComfyuiCanvasFunctionAdapter`](../../plugins/comfyui/src/main/java/fun/fengwk/kkstudio/plugin/comfyui/ComfyuiCanvasFunctionAdapter.java) 校验入参，前置下载或读取引用的图像/音频资源，通过 [`StandardComfyuiClient`](../../plugins/comfyui/src/main/java/fun/fengwk/kkstudio/plugin/comfyui/StandardComfyuiClient.java) 上传素材至 ComfyUI 输入目录，提交 Prompt 队列并通过 `/history/{promptId}` 轮询结果；路径段与 query 值统一经 `common.uri.UrlEncoding` 编码；
  - 提示任务：等待按原任务 ID 读取固定结果回执；取消或撤权按 Canvas 节点和请求 ID 定位任务，无需依赖插件进程中的状态。成员撤权或停用账号时，提示任务与受影响的会话执行树在同一个事务批次内停止。
  - 产物物化：解析输出节点中的视频文件，下载并写入 Storage 形成不可变 `Blob`，返回 Canvas 节点执行结果。
- **出站目标策略**：启用配置在保存/实例装配时校验目标，Config Sync 的预检与应用也执行目的地校验；DNS 校验覆盖目标的全部实际解析地址，连接固定使用同一次解析的已校验 IP。请求不会自动跟随重定向；若响应包含重定向目标，只校验该目标是否符合策略，不连接目标，也不向其转发凭据。ComfyUI API 不经系统 HTTP 代理，以保证连接可固定到已校验 IP。

---

## Media 插件

[`plugins/media`](../../plugins/media/pom.xml) 提供通用的本地或无凭据媒体处理能力。

- **类与包**：[`fun.fengwk.kkstudio.plugin.media`](../../plugins/media/src/main/java/fun/fengwk/kkstudio/plugin/media/)，安装定义为 [`MediaPlugin`](../../plugins/media/src/main/java/fun/fengwk/kkstudio/plugin/media/MediaPlugin.java)，自动配置为 [`MediaAutoConfiguration`](../../plugins/media/src/main/java/fun/fengwk/kkstudio/plugin/media/MediaAutoConfiguration.java)。
- **认证契约**：`PluginAuthSpec.None`，无需认证，不持有凭据；本地 `image.crop` 配置与执行均不发起网络请求。
- **配置项**：`enabled`（布尔值，默认 `true`）。停用时实例贡献的 Canvas 函数目录为空。
- **Canvas 适配器**：[`MediaFunctionAdapter`](../../plugins/media/src/main/java/fun/fengwk/kkstudio/plugin/media/MediaFunctionAdapter.java)，在 Canvas 域仅注册单个 `image.crop` 函数，解码完整栅格前先通过 `ImageIO` 读取头部真实宽高以校验单边与总像素上限，再执行本地无模型依赖的矩形裁剪并输出 PNG 格式图像。该函数只处理已授权的 Storage 资源，不发起 HTTP 请求；远端媒体 staging 是宿主资源端口的独立能力，不由本地 crop 调用。

---

## MiniMax Mavis 插件

[`plugins/minimax-mavis`](../../plugins/minimax-mavis/pom.xml) 接入 MiniMax Mavis 私有网关，通过独立 `PluginTool` 提供多模态感知与生成工具；这些工具由插件宿主按插件 ID 列出和执行，不进入 Harness 模型工具目录。

- **类与包**：[`fun.fengwk.kkstudio.plugin.minimaxmavis`](../../plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/)，安装定义为 [`MiniMaxMavisPlugin`](../../plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisPlugin.java)，自动配置为 [`MiniMaxMavisAutoConfiguration`](../../plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisAutoConfiguration.java)。
- **认证契约**：`DeepLink` 认证，固定候选区域为 `CN`（中国大陆）与 `EN`（国际区）。
  - Prepare 阶段返回官方登录链接与单次 `authAttemptId`；
  - Complete 阶段接收回调，以 capability catalog 验证 callback token 并换取凭据持久化，未验签 JWT claim 仅约束本地期限；
  - 自动续期：实现 [`PluginCredentialRefresher`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginCredentialRefresher.java)，由 [`MiniMaxMavisCredentialRefresher`](../../plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisCredentialRefresher.java) 在凭据即将过期且租约有效时自动向网关续期。
- **配置项**：`enabled`（布尔值，默认 `true`）；受控配置 Schema 仅有此开关，传输超时与固定 CN/EN origin 由内部常量定义，静态工具 Schema 保持稳定并在调用期解析当前 endpoint。网关 API 使用 HTTPS。
- **执行边界**：调用在访问凭据、解析资源和请求网关前，先归一化参数并按静态输入 Schema 校验。生成类调用可能产生外部副作用；工具自行将断连或超时等不确定结果保留为失败，不自动重放；批量调用部分成功时逐项表达结果。请求不自动跟随重定向，重定向目标只作目的地策略校验，不建立连接或转发凭据。Mavis API 直连，以确保连接固定到宿主策略已校验的地址。
- **PluginTool 工具集**：
  由 [`MiniMaxMavisInstance`](../../plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisInstance.java) 通过 `contributions(PluginTool.class)` 贡献 15 项独立工具（能力标识为 kebab-case；工具名称与描述来自静态定义，不代表模型工具面）：
  - **搜索与提取**：
    - `mavis_web_search`（能力 `web-search`）：公共互联网网页搜索；
    - `mavis_extract_web`（能力 `extract-web`）：网页全文正文与结构化提取；
    - `mavis_image_search`（能力 `image-search`）：图片关键词搜索；
    - `mavis_reverse_image`（能力 `reverse-image`）：以图搜图（图片反向搜索）。
  - **多模态理解**：
    - `mavis_understand_image`（能力 `understand-image`）：图片问答与视觉理解；
    - `mavis_understand_audio`（能力 `understand-audio`）：音频文件内容理解与分析；
    - `mavis_understand_video`（能力 `understand-video`）：视频内容多模态分析。
  - **语音与音色**：
    - `mavis_asr`（能力 `asr`）：自动语音识别；
    - `mavis_tts`（能力 `tts`）：单句文本转语音；
    - `mavis_tts_batch`（能力 `tts-batch`）：长文本/多段批量语音合成；
    - `mavis_list_voices`（能力 `list-voices`）：枚举网关支持的音色列表。
  - **生成类**：
    - `mavis_generate_image`（能力 `generate-image`）：文本生成图片；
    - `mavis_generate_music`（能力 `generate-music`）：音乐生成；
    - `mavis_submit_video` 与 `mavis_query_video`（能力 `submit-video` 与 `query-video`）：异步视频生成任务提交与轮询查询。

---

## OpenCLI 插件

[`plugins/opencli`](../../plugins/opencli/pom.xml) 与外部 OpenCLI Hub 服务桥接，提供图形化 Canvas Function。

- **类与包**：[`fun.fengwk.kkstudio.plugin.opencli`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/)，安装定义为 [`OpenCliPlugin`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliPlugin.java)，自动配置为 [`OpenCliAutoConfiguration`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliAutoConfiguration.java)。
- **认证契约**：静态密钥认证（`apiKey`，上下文字段为 `baseUrl`），同时支持可选的受保护私有身份 `instanceId`。两者通过 Plugin Secret API 的 `KEEP`/`SET`/`CLEAR` 管理，绝不回读明文或进入普通配置与导出；`instanceId` 仅在发送执行请求前从同一 scoped snapshot 取出填入请求体，未配置时由 Hub 自由路由。已有凭据时修改 `baseUrl` 须确认清除旧凭据。本地秘密已录入仅使管理面投影为 `CONNECTED`，Hub 可达性与浏览器侧登录状态由连接检查或实际请求判定。
- **配置项**：
  - 核心连接与超时：`enabled`（默认 `false`）、`baseUrl`、`connectTimeoutMillis`、`requestTimeoutMillis`、`longPollTimeoutMillis`；响应及输出大小限制由客户端固定控制；
  - `gptImage2` 子配置：`paidEnabled`、`askTimeoutSeconds`、`hubExecutionTimeoutMillis`、`maxWaitMillis`；
  - `seedance` 子配置：`enabled`、可选 `workspaceId`、`retry`、`hubExecutionTimeoutMillis`、`statusPollIntervalMillis`、`maxWaitMillis`。
- **HTTP 预算与去敏边界**：每次请求前解析局部单 Bearer 凭据并冻结单调时钟 deadline，覆盖握手与完整响应体读取且不随 read 重置；资源响应要求正数 `Content-Length` 与元数据大小一致，拒绝短读和超长，到期由独立线程触发 watchdog 关闭流并在 EOF、失败或显式关闭时注销。非 2xx 响应、未知状态与提交失败只暴露固定分类、HTTP 状态和阶段名，远端响应体、URL/Header 及底层异常细节均不进入公开异常或诊断日志。
- **连接检查能力**：实现 [`PluginConnectionCheck`](../../platform/plugin-api/src/main/java/fun/fengwk/kkstudio/platform/plugin/PluginConnectionCheck.java)（[`OpenCliConnectionCheck`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliConnectionCheck.java)），通过 `probeConnection()` 进行用户触发的只读连通性探测，并将类型化结果投影为 `Reachability`、`Authentication` 与 `BrowserSession` 三个维度。配置保存、Config Sync 预检/应用和连接检查均校验启用目标；DNS 校验覆盖全部实际解析地址，连接固定到同一次解析中的已校验 IP。OpenCLI Hub API 使用 HTTP(S)，不自动跟随重定向；重定向目标只作策略校验，不会被联系或转发凭据。OpenCLI API 直连，不经可能妨碍 IP 固定的系统 HTTP 代理。
- **Canvas 适配器**：
  提供两个独立的 Canvas 函数适配器，画布任务将规范化后的 Hub origin 与外部执行 ID、上传引用或资产 ID 一并写入 checkpoint，恢复、重试与取消只接受当前 Hub 来源的引用（来源不匹配或缺少来源时恢复为 `UNKNOWN` 并跳过远端取消）：
  - [`GptImage2CanvasFunctionAdapter`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/GptImage2CanvasFunctionAdapter.java)：适配 ChatGPT 图像生成，通过 OpenCLI Hub 提交 Prompt，等待执行并收集输出图像写入 Storage；
  - [`SeedanceCanvasFunctionAdapter`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/SeedanceCanvasFunctionAdapter.java)：适配即梦（Seedance）视频生成，由 [`OpenCliReferenceUploader`](../../plugins/opencli/src/main/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliReferenceUploader.java) 预先将引用素材上传至 Hub，发起长轮询生成任务并在终态物化视频结果。提交查询仅在 Hub 正常返回 `SUCCEEDED` 或 `FAILED` 终态且 stdout 同时报告 `status: failed`、`submitted: false` 和提交请求计数为零时判定未创建任务；`prepared` 或仅 `submitted: false` 不足以判定。已知资产 ID 后，只有资产明确返回 `failed` 或 `cancelled` 才按失败处理；查询超时、Hub 状态或输出无法确认、视频下载或物化失败均转为 `UNKNOWN` 并保留资产 ID。人工恢复为原资产开启新的有界观察窗口，已终结的 status 查询不再复用，未确认终态的查询 ID 则保留；普通重领取沿用原窗口。没有资产 ID 时用绑定到当前 Hub 的原执行 ID 查询提交。两种恢复均不重新上传或提交。

---

## 源码与测试

各插件的测试均就近组织在子模块的 `src/test/java` 下，遵循全仓测试规范，主要采用纯单元测试与本地 HTTP 模拟服务器：

- **ComfyUI**：[`plugins/comfyui/src/test/java`](../../plugins/comfyui/src/test/java/fun/fengwk/kkstudio/plugin/comfyui/)
  - [`ComfyuiPluginTest.java`](../../plugins/comfyui/src/test/java/fun/fengwk/kkstudio/plugin/comfyui/ComfyuiPluginTest.java)：安装期 Schema、默认值与认证规范校验；
  - [`StandardComfyuiClientTest.java`](../../plugins/comfyui/src/test/java/fun/fengwk/kkstudio/plugin/comfyui/StandardComfyuiClientTest.java)：HTTP 客户端契约与解析；
  - [`H3PromptWorkflowTest.java`](../../plugins/comfyui/src/test/java/fun/fengwk/kkstudio/plugin/comfyui/H3PromptWorkflowTest.java)：MiniMax H3 工作流生成与 JSON 映射校验。
- **Media**：[`plugins/media/src/test/java`](../../plugins/media/src/test/java/fun/fengwk/kkstudio/plugin/media/)
  - [`MediaPluginTest.java`](../../plugins/media/src/test/java/fun/fengwk/kkstudio/plugin/media/MediaPluginTest.java)：无凭据插件安装与开关装配；
  - [`MediaFunctionAdapterTest.java`](../../plugins/media/src/test/java/fun/fengwk/kkstudio/plugin/media/MediaFunctionAdapterTest.java)：函数参数校验与调用适配。
- **MiniMax Mavis**：[`plugins/minimax-mavis/src/test/java`](../../plugins/minimax-mavis/src/test/java/fun/fengwk/kkstudio/plugin/minimaxmavis/)
  - [`MiniMaxMavisPluginTest.java`](../../plugins/minimax-mavis/src/test/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisPluginTest.java)：DeepLink 声明与区域参数；
  - [`MiniMaxMavisCredentialRefresherTest.java`](../../plugins/minimax-mavis/src/test/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisCredentialRefresherTest.java)：凭据自动续期逻辑；
  - [`tool/MavisToolDefinitionsTest.java`](../../plugins/minimax-mavis/src/test/java/fun/fengwk/kkstudio/plugin/minimaxmavis/tool/MavisToolDefinitionsTest.java)：独立工具的名称与 Schema 定义。
- **OpenCLI**：[`plugins/opencli/src/test/java`](../../plugins/opencli/src/test/java/fun/fengwk/kkstudio/plugin/opencli/)
  - [`OpenCliPluginTest.java`](../../plugins/opencli/src/test/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliPluginTest.java)：Schema 校验、secrets 声明与实例配置；
  - [`OpenCliCanvasFunctionAdaptersTest.java`](../../plugins/opencli/src/test/java/fun/fengwk/kkstudio/plugin/opencli/OpenCliCanvasFunctionAdaptersTest.java)：GPT Image 与 Seedance 两个 Canvas 适配器的参数映射与执行模拟。

---

上级：[系统设计](../system-design.md)。相关文档：[Platform Plugin API](platform-plugin-api.md)、[Platform](platform.md)、[Canvas](canvas.md)、[Harness Runtime](harness-runtime.md)、[Frontend](frontend.md)。
