# Plugins

Server 按发起人隔离插件配置和凭据。OpenCLI 提供 Hub 客户端与连接检查，MiniMax Mavis 提供 Agent 在活跃回合中调用的工具。

[插件模块](../../server/plugins/pom.xml)使用 Platform Plugin API 实现插件，在启动时通过自动配置注册。[Web 的运行时依赖](../../server/web/pom.xml)决定发行包包含哪些插件。

## OpenCLI Hub

[`opencli`](../../server/plugins/opencli/pom.xml) 提供通用执行与查询客户端，不向 Agent 注册工具。以下路径均相对 Hub 的 `baseUrl`。

- **配置与凭据**：`enabled` 默认 `false`，启用时必须配置 `baseUrl` 并通过出站目标检查。`StaticKey` 的 `apiKey` 与可选私有身份 `instanceId` 只通过秘密补丁管理。更换地址须确认重置已有凭据。客户端每次请求读取凭据，只有执行请求体可带 `instanceId`，省略时由 Hub 路由。
- **连接检查**：只读请求 `GET /api/resources/dates`，成功响应中的 `data` 必须为数组。远端返回 401 或 403 时作废已用凭据快照。
- **执行与查询**：`POST /api/opencli/execute` 接收非空 `argv`（每项非空）和 `timeoutMillis`（1–1800000 毫秒）。用 `GET /api/executions/{id}?waitSeconds=…` 查询，ID 匹配 `[A-Za-z0-9-]{1,64}`，等待范围 0–120 秒。等待为 0 时用普通请求超时，否则用长轮询超时。
- **传输**：`connectTimeoutMillis`、`requestTimeoutMillis`、`longPollTimeoutMillis` 默认分别为 5000、120000、130000 毫秒。直连校验后的固定 IP，不自动跟随重定向。按单调时钟计算总截止时间，超时主动关流。响应与请求头中的敏感信息不得写入日志或错误说明。

## 执行期插件工具机制

Agent 在活跃回合内通过 `kk-cli plugin list` 发现工具、通过 `kk-cli plugin call` 发起调用：

- **用户作用域租约**：Server 从冻结执行记录解析发起人与会话，按 `(ownerUserId, pluginId)` 租用个人实例，禁止跨用户调用。
- **有界文件直传与落盘**：文本/枚举参数支持有界 UTF-8 文件读取。文件类参数先经签名 PUT 流式直传并校验大小与 SHA-256 后改写为操作级资源引用。返回的文件产物经签名 GET 校验并原子发布到冻结工作区受管 Temp，仅输出绝对路径而不暴露签名地址。
- **失败说明回传**：插件工具以 `error=true` 结果报告的失败正文原样回传给 Agent，Studio 判定的失败（例如工具不存在或输入文件校验失败）以 `issue` 说明；失败结果中超过 64 KiB 的文本与二进制同样写入受管 Temp 并输出绝对路径。
- **不确定结果不重放**：成功时将产出转为会话持有并释放暂存上传，失败时直接释放。结果不明时短期保留输入与暂存产出，查询仅读原回执，不重放执行。

## MiniMax Mavis
- **Media（`media`）**：仅配置 `enabled`（默认 `true`），无需凭据或外部图像服务；仅处理已获准读取的存储资源，先读图像头核对单边与总像素上限再解码裁剪输出 PNG。
[`minimax-mavis`](../../server/plugins/minimax-mavis/pom.xml) 采用固定 `CN` / `EN` 区域的 `DeepLink` 两阶段授权与后台租约自动续期。普通配置仅含 `enabled`（默认 `true`），HTTPS 直连固定 IP、不跟随重定向且不确定结果不重放。工具输入 schema 与网关工具目录的请求结构一致，参数原样作为请求体发送；URL 字段接受公开 HTTP(S) 地址或当前会话的 `resource://files/<uuid>`，后者在发送前解析为短期 HTTPS 地址。提供 15 项 `PluginTool`：

- 搜索与提取：`mavis_web_search`、`mavis_extract_web`、`mavis_image_search`、`mavis_reverse_image`；
- 多模态理解：`mavis_understand_image`、`mavis_understand_audio`、`mavis_understand_video`；
- 语音与音色：`mavis_asr`、`mavis_tts`、`mavis_tts_batch`、`mavis_list_voices`；
- 内容生成：`mavis_generate_image`、`mavis_generate_music`、`mavis_submit_video`、`mavis_query_video`；
- 返回结果：图片搜索与以图搜图返回网关 JSON，不下载图片。语音、图片、音乐生成和已完成的视频查询把媒体转存为会话资源；视频未完成时返回网关 JSON。批量工具按顺序转存全部成功项，有失败项时在资源之后附上 `failed_items`。成功项超过 10 个、媒体地址缺失或不是 HTTPS 时返回错误。

## 验证入口

[OpenCLI 测试](../../server/plugins/opencli/src/test)覆盖 Hub 传输与连接检查；[MiniMax Mavis 测试](../../server/plugins/minimax-mavis/src/test)覆盖配置校验、凭据刷新、工具定义与媒体处理。

## 参考文档

- [Platform Plugin API](platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[Server](README.md) · [系统设计](../system-design.md)
