# Plugins

Server 按发起人隔离插件配置和凭据。OpenCLI 提供 Hub 客户端与连接检查，MiniMax Mavis 提供 Agent 在活跃回合中调用的工具。

[插件模块](../../server/plugins/pom.xml)使用 Platform Plugin API 实现插件，在启动时通过自动配置注册。[Web 的运行时依赖](../../server/web/pom.xml)决定发行包包含哪些插件。

## OpenCLI Hub

[`opencli`](../../server/plugins/opencli/pom.xml) 提供通用执行与查询客户端，不向 Agent 注册工具。以下路径均相对 Hub 的 `baseUrl`。

`enabled` 默认 `false`。启用时必须配置 `baseUrl` 并通过出站目标检查。只接受 HTTP(S) 源地址，可带端口和末尾 `/`，不能带其他路径、用户信息、查询或片段。`StaticKey` 的 `apiKey` 与可选私有身份 `instanceId` 只通过秘密补丁管理。更换地址须确认重置已有凭据。

客户端每次请求都读取凭据，收到 401 或 403 时作废本次使用的凭据快照。只有执行请求体可带 `instanceId`，省略时由 Hub 路由。

- **连接检查**：只读请求 `GET /api/resources/dates`，成功响应中的 `data` 必须为数组。禁用或缺凭据时不发请求；出站策略拒绝返回 400。收到其他 HTTP 错误或响应格式异常只能证明 Hub 可达，不能认定认证成功。
- **上传**：`POST /api/resources/uploads` 一次发送一个正长度文件，响应 `data.items` 必须恰有一项，返回规范的 `/resources/` 路径。上传流不能重放。
- **执行与查询**：`POST /api/opencli/execute` 接收非空 `argv`（每项非空）和 `timeoutMillis`（1–1800000 毫秒）。用 `GET /api/executions/{id}?waitSeconds=…` 查询，ID 匹配 `[A-Za-z0-9-]{1,64}`，等待范围 0–120 秒。等待为 0 时用普通请求超时，否则用长轮询超时。
- **结束与取消**：`PENDING`、`RUNNING` 还未结束；`SUCCEEDED`、`FAILED`、`TIMED_OUT`、`CANCELLED` 是终态。等候期间遇到临时通信故障可重读状态，不重新提交执行。`POST /api/executions/{id}/cancel` 尝试取消排队任务，不保证取消成功。
- **产物**：`stdout` 可能被截断。下载优先用 `downloadUrl`，缺失时用 `contentUrl`。为避免把凭据发往其他地址，只允许 Hub 同源 `/api/resources/` 下的地址。`Content-Length` 须为正且与产物大小一致。

客户端直连校验后的固定 IP，不自动跟随重定向。JSON 响应最多 16 MiB。按单调时钟计算总截止时间，超时主动关流。响应与请求头中的敏感信息不得写入日志或错误说明。

| 超时配置（毫秒） | 默认值 | 允许范围 |
| --- | --- | --- |
| `connectTimeoutMillis` | 5000 | 1–120000 |
| `requestTimeoutMillis` | 120000 | 1000–1800000 |
| `longPollTimeoutMillis` | 130000 | 121000–600000 |

## 执行期插件工具机制

Agent 在活跃回合内通过 `kk-cli plugin list` 发现工具、通过 `kk-cli plugin call` 发起调用：

- **选择实例**：Server 核对执行、回合、工作目录和来源环境，从执行开始时固定的记录取得发起人与会话，只租用发起人的插件实例。按插件筛选时，未安装的插件返回空列表。
- **复核权限**：调用工具前和工具正常返回后都要检查执行授权。中途失权时返回 `EXECUTION_FORBIDDEN`，不交付工具结果；这不代表远端操作已经撤销。
- **有界文件直传与落盘**：文本/枚举参数支持有界 UTF-8 文件读取。文件类参数先经签名 PUT 流式直传并校验大小与 SHA-256 后改写为操作级资源引用。返回的文件产物经签名 GET 校验并原子发布到冻结工作区受管 Temp，仅输出绝对路径而不暴露签名地址。
- **失败说明回传**：插件工具以 `error=true` 结果报告的失败正文原样回传给 Agent，Studio 判定的失败（例如工具不存在或输入文件校验失败）以 `issue` 说明；失败结果中超过 64 KiB 的文本与二进制同样写入受管 Temp 并输出绝对路径。
- **结果与回执**：交付结果时，Server 将其中的暂存资源转为会话持有，正常结束后释放暂存上传。工具抛出运行时异常或被中断时，结果未知，不重放。带文件直传的调用在本节点按执行、工具目标和操作 ID 保存回执 5 分钟，结果未知时暂留输入和暂存产物。查询只读回执；普通调用不走这套传输流程。工具已完成但本地保存失败时，CLI 提示失败，不重新调用。

## MiniMax Mavis

[`minimax-mavis`](../../server/plugins/minimax-mavis/pom.xml) 的普通配置只有 `enabled`（默认 `true`）。启用后即可发现工具，**能列出工具不代表已经授权**。禁用后不提供工具。

1. 用户选择 `CN` 或 `EN` 发起深链授权，登录后提交同一区域的回调。两区分别使用 `minimax-cn://auth-callback` 和 `minimax://auth-callback`，不得带路径或片段。回调最多 16384 字符、32 个查询字段，必须恰有一个非空 `accessToken`（最多 8192 字符）。回调含凭据，不得写入日志。首次登录和续期后，取凭据有效期中点与取得后第 7 天中较早者作为下次刷新时间。
2. 工具定义来自本地资源，启动不访问网关。调用时先核对网关能力目录，实例按区域缓存目录 5 分钟。网关缺少该能力时返回 `MAVIS_CAPABILITY_UNAVAILABLE`，不提交请求，也不修改工具列表。
3. 读取目录和发送能力请求前分别取凭据。取不到则返回 `MAVIS_CREDENTIAL_<原因>`，不发对应请求。网关拒绝认证时只作废该请求使用的凭据快照，再次调用若提示 `MAVIS_CREDENTIAL_REAUTH_REQUIRED`，须重新授权。

工具参数按网关请求结构提交。URL 字段接受公开 HTTP(S) 地址或 `resource://files/<uuid>`，后者在发送前由宿主核实会话持有权或本次上传记录，换成短期 HTTPS 地址。网关请求使用 HTTPS，连接固定到获准的 IP，不跟随重定向，不重放结果不明的请求。

### 工具与结果

[工具名与网关接口映射](../../server/plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MavisCapability.java)同时定义每种请求的超时：语音合成、图片与音乐生成、提交视频为 600 秒，多模态理解为 300 秒，其余为 120 秒。

- 搜索与提取：`mavis_web_search`、`mavis_extract_web`、`mavis_image_search`、`mavis_reverse_image`；
- 多模态理解：`mavis_understand_image`、`mavis_understand_audio`、`mavis_understand_video`；
- 语音与音色：`mavis_asr`、`mavis_tts`、`mavis_tts_batch`、`mavis_list_voices`；
- 内容生成：`mavis_generate_image`、`mavis_generate_music`、`mavis_submit_video`、`mavis_query_video`。

网关响应上限 8 MiB。直接作为工具结果返回的 JSON 超过 512 KiB 时返回 `MAVIS_RESPONSE_TOO_LARGE`。图片搜索与以图搜图返回网关 JSON，不下载图片。语音、图片、音乐生成和已完成的视频查询把媒体转存为会话资源；视频未完成时返回网关 JSON。

批量工具按顺序转存全部成功项，有失败项时在资源之后附上 `failed_items`。成功项超过 10 个、媒体地址缺失或不是 HTTPS 时返回错误。

## 验证入口

[OpenCLI 测试](../../server/plugins/opencli/src/test)覆盖 Hub 传输与连接检查；[MiniMax Mavis 测试](../../server/plugins/minimax-mavis/src/test)覆盖配置校验、凭据刷新、工具定义与媒体处理。

## 参考文档

- [Platform Plugin API](platform-plugin-api.md)：构建期插件纯 SPI，包含身份注册、配置凭据隔离与受控端口
- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[Server](README.md) · [系统设计](../system-design.md)
