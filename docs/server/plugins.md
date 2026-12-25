# Plugins

内置插件有两种用法：Agent 在回合中调用工具（`PluginTool`），或者成员在画布上运行函数（Canvas Function）。前者通过执行期命令发现工具，后者直接从画布选择函数。配置与凭据按发起人隔离。

[插件模块](../../server/plugins/pom.xml)使用 Platform Plugin API 实现插件，在启动时通过自动配置注册。[Web 的运行时依赖](../../server/web/pom.xml)决定发行包包含哪些插件。

## 内置插件总览

| 插件 | 认证方式 | 工具或函数 | 用途与限制 |
| --- | --- | --- | --- |
| [`comfyui`](../../server/plugins/comfyui/pom.xml) | `StaticKey`（`apiKey`） | Canvas Function（`minimax-h3-ref2va`） | 驱动受控工作流，通过 `agentIdFields` 声明个人零工具 Builtin Agent 执行 Prompt 策略任务 |
| [`media`](../../server/plugins/media/pom.xml) | `None` | Canvas Function（`image.crop`） | 在 Server 上裁剪矩形图片区域，预检宽高（≤ 16384）与总像素（≤ 4000 万），输出 PNG |
| [`minimax-mavis`](../../server/plugins/minimax-mavis/pom.xml) | `DeepLink` + 自动续期 | 15 项 `PluginTool` | 网页与图片搜索、多模态理解、ASR/TTS、音色枚举与内容生成 |
| [`opencli`](../../server/plugins/opencli/pom.xml) | `StaticKey`（`apiKey` + 可选 `instanceId`） | Canvas Function（`gpt-image-2`、`seedance2.0*`）+ 连接检查 | 通过 OpenCLI Hub 生成图片与视频，支持只读连接检查 |

## 执行期插件工具机制

Agent 在活跃回合内通过 `kk-cli plugin list` 发现工具、通过 `kk-cli plugin call` 发起调用：

- **用户作用域租约**：Server 从冻结执行记录解析发起人与会话，按 `(ownerUserId, pluginId)` 租用个人实例，禁止跨用户调用。
- **有界文件直传与落盘**：文本/枚举参数支持有界 UTF-8 文件读取。文件类参数先经签名 PUT 流式直传并校验大小与 SHA-256 后改写为操作级资源引用。返回的文件产物经签名 GET 校验并原子发布到冻结工作区受管 Temp，仅输出绝对路径而不暴露签名地址。
- **失败说明回传**：插件工具以 `error=true` 结果报告的失败正文原样回传给 Agent，Studio 判定的失败（例如工具不存在或输入文件校验失败）以 `issue` 说明；失败结果中超过 64 KiB 的文本与二进制同样写入受管 Temp 并输出绝对路径。
- **不确定结果不重放**：成功时将产出转为会话持有并释放暂存上传，失败时直接释放。结果不明时短期保留输入与暂存产出，查询仅读原回执，不重放执行。

## 各插件核心契约

- **ComfyUI（`comfyui`）**：支持 `enabled`、`baseUrl`（默认 `http://127.0.0.1:8188`）、`authMode`（`NONE` / `BEARER`）、超时轮询与工作流模板配置；可通过 `promptAgentId` / `promptMaxWaitMillis` 委托个人 Builtin Agent 处理提示词。该任务不使用工具，不绑定 Environment；成员失权或账号停用时按画布撤权规则停止。访问回环或私网地址须符合部署的出站白名单，直连校验后的固定 IP，不经系统 HTTP 代理且不自动跟随重定向。请求没有发出（包括目标被出站策略拒绝、连接未建立）或 `/prompt` 返回 4xx 时记为 `FAILED`；提交后的读写失败、5xx 与超时转为 `UNKNOWN`。轮询期间连接失败、超时与 5xx 不结束等待，到时限仍未完成时转为 `UNKNOWN`；ComfyUI 报告执行失败，或结果缺少工作流选定的输出时记为 `FAILED`。
- **Media（`media`）**：仅配置 `enabled`（默认 `true`），无需凭据或外部图像服务；仅处理已获准读取的存储资源，先读图像头核对单边与总像素上限再解码裁剪输出 PNG。
- **MiniMax Mavis（`minimax-mavis`）**：采用固定 `CN` / `EN` 区域的 `DeepLink` 两阶段授权与后台租约自动续期。普通配置仅含 `enabled`（默认 `true`），HTTPS 直连固定 IP、不跟随重定向且不确定结果不重放。工具输入 schema 与网关工具目录的请求结构一致，参数原样作为请求体发送；URL 字段接受公开 HTTP(S) 地址或当前会话的 `resource://files/<uuid>`，后者在发送前解析为短期 HTTPS 地址。提供 15 项 `PluginTool`：
  - 搜索与提取：`mavis_web_search`、`mavis_extract_web`、`mavis_image_search`、`mavis_reverse_image`；
  - 多模态理解：`mavis_understand_image`、`mavis_understand_audio`、`mavis_understand_video`；
  - 语音与音色：`mavis_asr`、`mavis_tts`、`mavis_tts_batch`、`mavis_list_voices`；
  - 内容生成：`mavis_generate_image`、`mavis_generate_music`、`mavis_submit_video`、`mavis_query_video`；
  - 返回结果：图片搜索与以图搜图返回网关 JSON，不下载图片。语音、图片、音乐生成和已完成的视频查询把媒体转存为会话资源；视频未完成时返回网关 JSON。批量工具按顺序转存全部成功项，有失败项时在资源之后附上 `failed_items`。成功项超过 10 个、媒体地址缺失或不是 HTTPS 时返回错误。部署没有资源网关时，生成类工具不发送请求。
- **OpenCLI（`opencli`）**：`apiKey`（修改 `baseUrl` 须清除旧凭据）与可选受保护 `instanceId` 仅经 Secret API 管理。支持只读连接检查、固定 IP 直连、单调总截止时间与看门狗关流，以及响应与 Header 全程脱敏：
  - 提交：Hub 返回 HTTP 2xx 与 `success: true` 信封即为受理，响应体 `status` / `code` 不作为判定条件。请求没有发出、凭据缺失或 Hub 以 4xx 拒绝时记为 `FAILED`，其他失败转为 `UNKNOWN`；
  - GPT Image：受理后等待 Hub 执行结束并取回图片。执行没有成功，或没有恰好返回一张图片时记为 `FAILED`；
  - Seedance：提交前生成并保存资产编号，以 `--asset-id` 传给 `jimeng-agent video`；可选 `maxCredits` 仅在设置后传递为 `--max-credits`。提交进程结束后，按 `jimeng-agent status --search-key` 查询该编号，直到视频就绪。提交进程从未启动（执行 `startedAt` 为空），或错误信封前缀为 `JIMENG_PREPARE_FAILED` / `JIMENG_SUBMIT_FAILED` / `JIMENG_SUBMIT_REJECTED` 时没有创建资产，记为 `FAILED`；其他提交结果（包括 `JIMENG_SUBMIT_UNCONFIRMED`）都以查询为准。资产状态为 `failed` 或 `cancelled` 时记为 `FAILED`；`card_pending`（需在即梦确认额度后人工恢复）与无法识别的状态转为 `UNKNOWN`；
  - 等待：连接失败、超时与 5xx 在等待时限内重试，到时限仍没有结果时转为 `UNKNOWN`，恢复后继续查询原执行或原资产。

## 验证入口

四个插件模块各自的单元测试与本地模拟 HTTP 测试位于 [`plugins/`](../../server/plugins/pom.xml) 下各子模块的 `src/test` 目录，覆盖配置校验、凭据刷新、工具定义、出站隔离与恢复语义。

## 参考文档

- [Platform Plugin API](platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [Canvas 规格契约](canvas/spec.md)：Canvas 命令与冲突枚举、Function 限额、HTTP 路由与持久化表字段
- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[Server](README.md) · [系统设计](../system-design.md)
