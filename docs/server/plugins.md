# Plugins

想验证 Hub 地址和密钥，在个人插件设置中检查 OpenCLI 连接；想让执行中的 Agent 调用 MiniMax Mavis，先用自己的账号授权，再从命令行访问个人模型上下文协议（MCP）服务 `user:minimax-mavis`。Server 按发起人隔离配置和凭据。两者都不提供可在内置 Agent 配置中勾选的直接工具（Direct Tool）。

[插件模块](../../server/plugins/pom.xml)使用 Platform Plugin API 实现插件，在启动时通过自动配置注册。[Web 的运行时依赖](../../server/web/pom.xml)决定发行包包含哪些插件。

## OpenCLI Hub

[`opencli`](../../server/plugins/opencli/pom.xml) 只提供 Hub 配置、静态密钥管理与只读连接检查，不向 Agent 注册工具。

`enabled` 默认 `false`。启用时必须配置 `baseUrl` 并通过出站目标检查。只接受 HTTP(S) 源地址，可带端口和末尾 `/`，不能带其他路径、用户信息、查询或片段。在个人插件设置中录入 `apiKey`；静态密钥只通过秘密补丁管理，不需要 OAuth 登录，也不自动续期。更换地址须确认重置已有凭据并重新录入密钥。

启用后每次检查都重新读取 `apiKey`，通过 Bearer 认证。要同时看到 `REACHABLE` 和 `ACCEPTED` 才能确认检查通过。收到 401 或 403 时显示 `REACHABLE` 和 `REJECTED`，只作废本次使用的凭据快照。

连接检查向 `baseUrl` 发送 `GET /api/resources/dates`。HTTP 2xx 响应的媒体类型必须为 `application/json`，正文必须包含 `success: true` 和数组 `data`。若声明 `Content-Length`，必须与实际字节数一致。禁用或缺凭据时不发请求；出站策略拒绝返回 400。收到其他 HTTP 错误或响应格式异常只能证明 Hub 可达，不能认定认证成功。

客户端直连校验后的固定 IP，不自动跟随重定向。JSON 响应最多 16 MiB。按单调时钟计算总截止时间，超时主动关流。响应与请求头中的敏感信息不得写入日志或错误说明。

| 超时配置（毫秒） | 默认值 | 允许范围 |
| --- | --- | --- |
| `connectTimeoutMillis` | 5000 | 1–120000 |
| `requestTimeoutMillis` | 120000 | 1000–1800000 |

## 执行期插件工具机制

仅在持有有效执行句柄的活跃执行内，先用 `kk-cli mcp list` 查看可用服务，再用 `kk-cli mcp list user:minimax-mavis` 查看工具和参数，通过 `kk-cli mcp call user:minimax-mavis --tool <工具名>` 调用。`user:` 服务在 Server 执行；环境设置中的 MCP 在 Daemon 执行，它的程序、网络和密钥都取自所在环境。

- **选择实例**：Server 核对执行、回合、工作目录和来源环境，从执行开始时固定的记录取得发起人与会话，只租用发起人的插件实例。目标未安装或未贡献该服务时不可用；凭据不可用的个人服务不进入总览，按服务查询会提示需要有效凭据。
- **复核权限**：调用工具前和工具正常返回后都要检查执行授权。中途失权时返回 `EXECUTION_FORBIDDEN`，不交付工具结果；这不代表远端操作已经撤销。
- **有界文件直传与落盘**：文本/枚举参数支持有界 UTF-8 文件读取。文件类参数先经签名 PUT 流式直传并校验大小与 SHA-256 后改写为操作级资源引用。返回的文件产物经签名 GET 校验并原子发布到冻结工作区受管 Temp，仅输出绝对路径而不暴露签名地址。
- **失败说明回传**：插件工具以 `error=true` 结果报告的失败正文原样回传给 Agent，Studio 判定的失败（例如工具不存在或输入文件校验失败）以 `issue` 说明；失败结果中超过 64 KiB 的文本与二进制同样写入受管 Temp 并输出绝对路径。

### 文件归属与回执

远端生成了文件，是否就能在工作区看到它？箭头表示一次个人 MCP 调用正常返回后的处理顺序。

```mermaid
---
title: 文件交付
---
flowchart TD
  A[插件返回暂存引用] --> B{执行仍获授权？}
  B -->|否| C[拒绝交付]
  B -->|是| D[核实本次暂存记录]
  D --> E[事务内转为会话持有]
  E --> F[签发下载地址]
  F --> G[命令行校验并落盘]
```

[调用服务](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/PluginCallService.java)只移交结果引用的资源，正常结束后释放暂存上传。CLI 本地保存失败不会重新调用工具。工具抛出运行时异常或被中断时，结果未知，不重放。

只有带文件直传的调用才走[本节点传输记录](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/PluginTransferLedger.java)。按操作 ID 查找时还要匹配执行与工具目标。结算后保留 5 分钟，到期由每分钟运行的清理任务回收；调用结果未知时暂留输入和暂存产物。序列化回执超过 256 KiB 时不缓存正文。查询只读回执，没有回执时 `issue` 提示 `tool result is unknown; call was not retried`，不能据此认定工具没有执行。

## MiniMax Mavis

[`minimax-mavis`](../../server/plugins/minimax-mavis/pom.xml) 的普通配置只有 `enabled`（默认 `true`）。需要启用且凭据有效才能通过 CLI 发现和调用服务；成功列出不代表网关提供全部工具对应的能力。

### 登录与续期

在个人插件设置中选择 `CN` 或 `EN`，登录后粘贴同一区域的深链回调；Mavis 不走 OAuth 浏览器自动回调。授权失败或尝试失效时重新发起登录。两区分别使用 `minimax-cn://auth-callback` 和 `minimax://auth-callback`，不得带路径或片段。回调最多 16384 字符、32 个查询字段，必须恰有一个非空 `accessToken`（最多 8192 字符）。回调含凭据，不得写入日志。

登录时先检查令牌剩余有效期严格大于 30 秒，再读取网关能力目录验证令牌。首次登录和续期后，取凭据有效期中点与取得后第 7 天中较早者作为下次刷新时间。

[续期处理器](../../server/plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisCredentialRefresher.java)区分三种失败：

- 确定未发出续期请求：`REFRESH_FAILED`，宿主延迟重试。
- 明确拒绝认证：`REAUTH_REQUIRED`，重新登录。
- 发送后断连、超时、响应缺少令牌或新令牌剩余有效期不超过 30 秒：`REFRESH_UNCERTAIN`。即使收到 HTTP 200，也不能证明旧令牌仍有效。宿主停止使用旧凭据，不重放续期，用户须重新登录。

### 调用前后在哪里检查

工具定义来自本地资源，启动不访问网关。一次[工具调用](../../server/plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisTool.java)按以下顺序执行：

1. 校验参数。只在[协议指定的 URL 字段](../../server/plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MiniMaxMavisResourceAccess.java)解析 `resource:` 和 `blob-upload:` 引用，如 `requests[].input_urls[]`。有效会话文件或本次已校验上传换成短期 HTTPS 地址，无效引用在调用网关前失败。普通 HTTP(S) 地址和提示词原样保留。支持引用不等于允许本地文件直传：只有 `mavis_reverse_image` 的 `image_url` 声明了直传参数。
2. 尝试占用实例内所有工具共享的 **8** 个并发名额之一。满载立即返回 `MAVIS_CALL_FAILED` 和 `MiniMax Mavis call could not be scheduled`，未访问网关，可稍后重试。仅凭该错误码不能判断是否已发送。
3. 取得目录锁后读取凭据，按区域缓存能力目录 5 分钟。缺少能力返回 `MAVIS_CAPABILITY_UNAVAILABLE`，不提交能力请求，也不修改工具列表。即使目录命中缓存，提交前也要重新取凭据。
4. 转存媒体时，每次下载 GET 和上传 PUT 前再取凭据。任一步取不到都返回 `MAVIS_CREDENTIAL_<原因>`，不发对应请求；若已进入转存阶段，生成操作可能已经完成。网关拒绝认证时只作废该请求使用的快照。

网关请求使用 HTTPS，连接固定到获准的 IP，不跟随重定向。连接超时 10 秒，目录与续期请求各限 30 秒。结果不明时不重放。

### 工具与结果

[工具名与网关接口映射](../../server/plugins/minimax-mavis/src/main/java/fun/fengwk/kkstudio/plugin/minimaxmavis/MavisCapability.java)同时定义每种请求的超时：语音合成、图片与音乐生成、提交视频为 600 秒，多模态理解为 300 秒，其余为 120 秒。

- 搜索与提取：`mavis_web_search`、`mavis_extract_web`、`mavis_image_search`、`mavis_reverse_image`；
- 多模态理解：`mavis_understand_image`、`mavis_understand_audio`、`mavis_understand_video`；
- 语音与音色：`mavis_asr`、`mavis_tts`、`mavis_tts_batch`、`mavis_list_voices`；
- 内容生成：`mavis_generate_image`、`mavis_generate_music`、`mavis_submit_video`、`mavis_query_video`。

网关响应上限 8 MiB。直接作为工具结果返回的 JSON 超过 512 KiB 时返回 `MAVIS_RESPONSE_TOO_LARGE`。图片搜索与以图搜图返回网关 JSON，不下载图片。语音、图片、音乐生成和已完成的视频查询把媒体转存为会话资源；视频状态不是 `succeeded` 时返回网关 JSON。

批量语音、图片与音乐生成没有成功项时返回网关 JSON。有成功项时先检查 `success_items` 不超过 10 个、每项 `output_url` 为有效 HTTPS 地址，再检查非空失败列表按 `{"failed_items":[...]}` 序列化后不超过 512 KiB（UTF-8）。超出结果预算返回 `MAVIS_RESPONSE_TOO_LARGE`，不开始转存。通过后依次转存，若有失败项，在资源之后附上失败项。

## 验证入口

[OpenCLI 测试](../../server/plugins/opencli/src/test)覆盖 Hub 传输与连接检查；[MiniMax Mavis 测试](../../server/plugins/minimax-mavis/src/test/java/fun/fengwk/kkstudio/plugin/minimaxmavis)中，`MiniMaxMavisResourceUriTest` 核对字段范围，`MiniMaxMavisToolFailureTest` 区分满载、失权和超限，`MiniMaxMavisCredentialRefresherTest` 区分未发送与收到过期令牌。

## 参考文档

- [Platform Plugin API](platform-plugin-api.md)：构建期 Plugin SDK、能力声明、授权与受控端口
- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 的运维与执行期命令参考

---

上级：[Server](README.md) · [系统设计](../system-design.md)
