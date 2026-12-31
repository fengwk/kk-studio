# HTTP 与安全边界规格

排查 HTTP 请求被拒时，先核对请求发往主站还是 IDE 站点，再检查请求来源、登录身份和角色。通过这些检查并不授予空间成员资格。浏览器如何附加账号头和处理错误，见[请求客户端](../../../client/web/src/shared/api/client.ts)。修改接口后用[契约产物测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/generated/TsContractArtifactTest.java)核对控制器定义与生成类型。

## Servlet Filter 顺序与放行契约

下表的值是注册优先级，前两项同级。入口页过滤器只设缓存头；真正查找文件和回落到入口页的是 Spring MVC 资源处理器。

| 顺序 | 边界层 | 生效范围与精确规则 |
| --- | --- | --- |
| `HIGHEST_PRECEDENCE + 10` | IDE 源隔离（`REQUEST, ERROR`，归属 IDE 模块） | 独立 IDE 源仅服务 Server 内嵌 `ide-static/` 的 `/ide-static/<ver>/lib/vscode/**`（1 年 `immutable` 本地直出）及 `/ide/{environmentId}/{viewId}/**`。视图下的 `__ide/bootstrap` 和 `__ide/session` 由网关处理，其余合规请求代理至目标 Environment，拒绝其余路径与 WS 升级（404）；主站源拒绝 `/ide/**` 与 `/ide-static/**`（404） |
| `HIGHEST_PRECEDENCE + 10` | Frontend 编译产物托管（`classpath:/static/`） | 对入口页外壳路由（GET 前端子路由及 HEAD `/`、`/index.html`）返回 `Cache-Control: no-cache`；对 `/assets/**` 返回 `max-age=31536000, public, immutable`；前端路由回落要求 GET 未命中资源、路径末段不含点，并排除 `/api`、`/actuator`、`/ws`、`/ide`、`/internal` 及其子路径 |
| `HIGHEST_PRECEDENCE + 20` | 账号、同源与角色门禁 | 全部 `/api/**` 设置 `Cache-Control: no-store`；依次执行宿主脚本与绑定路径放行 → 精确 `Origin` 校验 → LoginSession Cookie 认证 → 预期账号核对 → 管理员路径检查 |

### 认证与角色路径规则

[账号过滤器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/StudioAccountFilter.java)按下列顺序处理。已放行的请求不进入后续步骤。

1. **宿主安装与绑定**：`POST /api/daemon/bind` 与 `GET/HEAD /api/platform/environments/{environmentId}/(install|uninstall)-script`（过滤器按 `[1-9][0-9]{0,18}` 匹配环境编号）不检查浏览器 `Origin` 和登录 Cookie。绑定接口仍须核验一次性绑定码。
2. **精确 `Origin` 校验**：`/ws/client` 及剩余非 `GET/HEAD` 的 `/api/**` 请求都要检查，包括登录。须恰有一个 `Origin`，协议和主机忽略大小写、有效端口须与请求一致，不能带用户信息、路径、查询串或片段。不符返回 **403**（`code=forbidden`，`reason=INVALID_ORIGIN`）。
3. **会话认证**：`POST /api/auth/login` 通过来源检查后进入登录处理。其余 `/api/**` 与 `/ws/client` 要求有效登录 Cookie，失败返回 **401**（`code=unauthorized`，`reason=NOT_AUTHENTICATED`）。
4. **预期账号核对**：请求头 `X-Studio-Account` 携带页面所属账号的规范正十进制 ID，防止多个标签页共用 Cookie 时，旧页面以新账号写入。只要携带就须恰有一个且等于当前登录账号。浏览器会话的非 `GET/HEAD` 请求必须携带；GET/HEAD（含 `/ws/client` 握手）和自动化会话可以省略。不符同样返回 **401 NOT_AUTHENTICATED**。该请求头只用于核对，不授予权限。
5. **管理员门禁（`ADMIN`）**：`/api/users/**`、`/api/admin/**` 及 `/api/platform/**` 要求 `ADMIN` 角色（失败返回 **403**（`code=forbidden`，`reason=ADMIN_REQUIRED`）），以下个人作用域与只读目录路径除外：
   - 个人作用域：`/api/platform/{environments,storage/uploads,providers,models,agents,mcp-servers,skill-packages}/**`
   - 只读目录与设置：`GET/HEAD /api/platform/{settings/image-input,tools,model-catalog}`

### 路由匹配后的检查

认证成功后，过滤器把当前身份放入请求属性。Spring MVC 匹配到处理方法后，拦截器先于请求体绑定执行：

- [查询参数检查](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/QueryParameterConfiguration.java)拒绝 `/api/**` 参数值里的空字符。
- [执行资源检查](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/HarnessVisibilityConfiguration.java)在 `/api/harness/**` 要求当前身份，优先按路径变量 `threadId` 检查分支可见性，否则按 `sessionId` 检查会话。`/api/harness/interactions` 提供 `rootThreadId` 时按该分支检查。这些编号必须是规范正十进制，否则返回 400 `INVALID_ARGUMENT`。

## 部署标识与业务身份

- `GET /api/auth/deployment` 要求登录，返回 `{deploymentId}`；值是数据库 `system_identity.deployment_id` 的规范 UUID。同一数据库的节点使用同一值；该字段不代替账号、登录 Cookie、Daemon 注册令牌或集群节点 UUID。
- 用户、空间、文件夹、会话、Thread、环境、上传和临时回执等业务 ID 使用规范正十进制字符串（不超过有符号 64 位上限），不作为 JSON 数字发送。路径和查询参数同样使用十进制文本。版本和计数可为 `"0"` 的规则不适用于实体 ID。部署 ID、请求幂等键、节点、Daemon 实例、路由代次、IDE 视图和正式文件凭据仍是各自独立的 UUID。
- 绑定只兑换一次性绑定码，不接受浏览器账号代替环境授权。绑定结果包含 `deploymentId`，安装、卸载脚本以部署和环境共同选定本机实例。

## 非浏览器 WebSocket 升级

以下入口不用登录 Cookie。升级失败时由 WebSocket 入口直接返回状态，不套用业务 API 的错误表。

- **Daemon**：`GET /ws/daemon?environmentId=<正十进制 ID>` 要求 `Upgrade: websocket`，`Connection` 包含 `upgrade`，`environmentId` 恰好一个且为规范正十进制业务 ID。缺失或不合法返回 400。升级后单条二进制消息上限 1 MiB，只暂存一个未读数据块；收到文本以 1003 关闭，已有未读块又收到数据以 1009 关闭。禁用 Jetty 空闲超时，由 Mux 判断连接是否存活。
- **集群**：`GET /ws/cluster?source=<来源节点 UUID>&version=<发行版本>` 要求有效请求为 HTTPS 且 `Upgrade: websocket`，否则升级检查返回 400。握手限时 5 秒。升级后只接收二进制消息（单条上限 2 MiB），文本会关闭连接。

[集群准入](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/NodeMuxConnections.java)按以下条件判断：

1. 路径和查询串须与上述格式完全一致，版本与本机一致。来源不能是本机，双方都须有有效的内部 HTTPS 地址，请求主机和端口须匹配本机登记地址（默认端口 443）。
2. `X-KK-Cluster-` 前缀的 `Target`、`Timestamp`、`Nonce`、`Signature` 四个头必填，每个值最多 256 字符。HMAC-SHA256 的输入按换行连接方法、含查询串的路径、目标节点 UUID、毫秒时间戳和一次性 UUID。允许的时差默认 ±30 秒，本机记录两个时间窗口内的随机数，拒绝重复或记录表已满（65,536 条）的请求。
3. 上述准入校验失败返回 403。重复建连、并发竞争落败或已有连接登记地址与当前不符返回 409。

## HTTP 路由前缀归属

| 路径前缀 | 归属域 | 主要职责 |
| --- | --- | --- |
| `/actuator/health` | Web 健康检查 | Actuator 只公开健康端点。对象存储探测成功为 `UP`，异常为 `DOWN`，不返回桶名、地址、凭据或异常详情 |
| `/api/auth/**`、`/api/users/**` | Platform 账号域 | 内置登录、改密、登出与管理员用户管理 |
| `/api/platform/**`、`/api/me/**`、`/api/daemon/bind` | Platform 资产与设置域 | Provider、Model、Agent、Skill Package、MCP Server、Environment、绑定与上传、系统设置、插件、配置同步与 CLI 人工确认。Agent 和 Environment 的 `/shares` 按用户直接授权 |
| `/api/harness/**` | Platform 执行适配层 | 会话历史、线程控制、回合提交、交互审批、资源访问与调试 |
| `/api/spaces/**` | Studio 协作空间 | 空间、成员、目录树、分支、工作区与附件归档 |
| `/api/schedules/**` | Studio 个人定时任务 | 任务管理、运行记录与手动触发 |
| `/api/workbench/**` | Studio 用户工作台 | 跨空间标签、分支定位、可用 Agent 与环境（自有及获授权） |
| `/api/ide/**`、`/ide-static/**`、`/ide/{envId}/{viewId}/**` | IDE 模块 | 视图管理 API；独立 IDE Origin 下 `/ide-static/**` 本地直出 VS Code 核心静态文件，视图引导与会话探测、续期在网关处理，其余视图流量按规则代理至目标 Environment |

### 协作空间与目录

`GET /api/spaces` 列出当前账号加入的空间。`POST` 同路径提交 `{title}` 创建普通空间。空间对象为 `{id, title, ownerUserId, version}`，所有者是成员之一，成员无角色字段。以下路径相对 `/api/spaces/{spaceId}`。

- `GET /members` 查成员。Owner 用 `PUT /members/{userId}` 添加已启用账号，用 `DELETE /members/{userId}` 移出成员。成员可用 `DELETE /membership` 退出，Owner 退出前须转让，否则报 409 `OWNER_TRANSFER_REQUIRED`。
- Owner 用 `PATCH` 空间本身提交 `{title, expectedVersion}` 改名，用 `PUT /owner` 提交 `{userId, expectedVersion}` 转让给已启用成员。需要 Owner 的操作不接受系统 `ADMIN` 替代；非成员收到 404，普通成员收到 403 `SPACE_OWNER_REQUIRED`。
- Owner 用 `DELETE` 空间本身提交 `{name, expectedVersion}`。锁内校验版本和完整空间名；存在文件夹、会话或非 `ABORTED`、非 `DELETED` 的创建记录时返回 409 `SPACE_NOT_EMPTY`。成功返回 204。

`GET /tree` 返回当前成员可见的 `{folders, sessions}`，不使用目录版本。成员用以下前置条件修改目录；根父级在 JSON 请求中表示为 `null`。

| 接口 | 并发条件 |
| --- | --- |
| `POST /folders` | 提交 `name` 和可选 `parentId`，返回 `{id}`；不传父级则建在根层 |
| `PATCH /folders/{folderId}`、`PATCH /sessions/{id}` | 分别提交 `name` 与 `expectedName`、`title` 与 `expectedTitle`。已是目标名称时视为成功；否则核对原值 |
| `PUT /folders/{folderId}/position`、`PUT /sessions/{id}/position` | 分别提交 `parentId` 与 `expectedParentId`、`folderId` 与 `expectedFolderId`；`beforeId` / `afterId` 至多一个且必须是目标父级下的同类兄弟；不指定则放到末尾 |
| `DELETE /folders/{folderId}` | 有子文件夹或会话时返回 409 `FOLDER_NOT_EMPTY`；删除空文件夹时同事务停用指向它的任务并清除目标引用 |
| `PATCH /threads/{threadId}` | 提交 `name` 与 `expectedName` 修改分支名 |
| `DELETE /threads/{threadId}` | 请求体必带 `confirmation`（精确的 `会话名/分支名`）与布尔值 `lastBranch`；锁内发现是否为最后一个公开分支与确认不符时返回 409 `BRANCH_SCOPE_CHANGED` |

原值不符或位置参照失效返回 **409 `conflict`**（`DIRECTORY_CHANGED` 或 `DIRECTORY_ANCHOR_CHANGED`），回读目录后再提交。会话没有独立删除入口。删除最后一个公开分支时一并删除会话；只为 `MANAGED` 工作区登记清理，不删除 `EXISTING` 目录。

### 用户工作台标签

[标签接口](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchTabController.java)以 `/api/workbench/tabs` 为根，按当前账号隔离。`GET` 按 `position` 返回列表；`POST` 必带 `layout`，可带 `title`，追加到末尾。创建与修改返回 `{id, title, position, layout, version}`。

- `PATCH /{id}` 必带正十进制字符串 `expectedVersion`，另至少带 `title`、`layout`、`position` 之一。省略字段保持原值，`title: null` 清除标题。位置为从 0 开始且小于标签数的整数。
- `DELETE /{id}?expectedVersion=…` 成功返回 204。修改和删除锁定用户后检查版本；他人或不存在的标签返回 404，版本冲突返回 409 `version_conflict`。移动或删除使其他标签移位时，同事务递增这些标签的版本。
- [布局校验](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/workbench/TabInput.java)：`layout` 为 `{layout, bindings}`，重新序列化后 UTF-8 不超过 32 KiB。内层布局树从深度 1 开始，最深 8 层，最多 8 个 `{paneId}` 叶子。分割节点为 `{splitId, axis, ratio, first, second}`，轴为 `X` 或 `Y`，比例严格在 0 与 1 之间。节点 UUID 在树内唯一。
- `bindings` 键集必须恰为全部 `paneId`，值按 `kind` 选择：`empty` 无其他字段，`thread` 必带 `threadId`，`vscode` 必带 `environmentId`、可带 `directory`。标题与目录字符串分别最多 128、4096 个 UTF-16 代码单元，不能全为空白、含 ISO 控制字符或无法编码为 UTF-8。

保存布局不代表能打开目标。恢复 `thread` 窗格时，用 [GET /api/workbench/threads/{threadId}](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/workbench/WorkbenchThreads.java) 定位 `{spaceId, sessionId}`；仅返回当前账号可见的 `USER` 根分支，内部子分支或已失权返回 404。`vscode` 绑定不保存视图身份，打开时另查环境使用权。

### 工作台可用资产与 Agent 权限

`GET /api/workbench/agents` 和 `GET /api/workbench/environments` 列出自有和直接借用的资产，不需要先加入空间。`GET /api/spaces/{spaceId}/agents` 和 `GET /api/spaces/{spaceId}/environments` 先检查成员资格，再用[同一套投影](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceResourceProjection.java)。借到 Local Agent 却找不到它时，先核对是否也获准使用它绑定的环境；没有环境使用权时列表会过滤该 Agent。

- **配置上限**：列表的 `cliPermissions` 是 Agent 允许的权限，不是借用者已选权限。`cliAvailable` 标记 Builtin Agent 是否配置了 `shell`，不能用它判断 Local Agent 的执行权限。
- **本人有效权限**：`GET /api/platform/agents/{id}/shares/me/cli-permissions` 返回 `{cliPermissions}`。所有者取当前上限，借用者取本人选择与当前上限的交集。新直授默认选择 `READ`，上限不含它时结果为空。空列表不能证明直授仍有效。
- **修改本人选择**：仅受领人可 `PUT` 同一路径，以 `{cliPermissions}` 整体替换，成功返回 204。可选 `READ`、`COLLABORATE`、`ORGANIZE`、`MANAGE_AGENT`、`MANAGE_SCHEDULE`、`MANAGE_RESOURCE`、`SHARE`、`DELETE`，允许空数组。未知或重复项返回 400，合法项超出当前上限返回 403 `CLI_NOT_GRANTED`。退出直授用 `DELETE /api/platform/agents/{id}/shares/me`，再获授时从默认选择开始。见[直授与权限测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/catalog/definition/DirectShareIntegrationTest.java)。

### 人工确认与 IDE 异常恢复

- `GET /api/me/cli-confirmations/{requestId}` 按登录账号与请求 UUID 查看操作、目标、名称、过期时间和适用的受领人或分支范围。`POST` 同路径提交 `{name}`，批准后返回 `{confirmation}`。执行期 CLI 不能代替用户批准。
- `POST /api/ide/environments/{environmentId}/recovery` 必带 `{cursor, key, version, document, offset, delete}`。列举时 `key`、`version` 为空串，`document`、`offset` 为 0，`delete` 为 false，首次 `cursor` 为空串。读取或删除使用返回的键和版本、空游标，文档序号为 0–255，偏移非负；删除时二者必须为 0。服务端在调用前与取得恢复结果后核验环境使用权。

### 正式文件

`resource://files/<UUID>` 的 UUID 是可分享的读取凭据 `fileToken`，不是内部 Blob ID；`blob-upload:<正十进制 ID>` 是上传引用，不是读取凭据。已登录的调用方可用 `GET /api/harness/files?fileToken=<UUID>` 预览，`download=true` 改为附件下载。凭据不存在或被撤销返回 404；开始读流前重新认证同一账号并核对凭据，读取期限 5 分钟。也可通过 `POST /api/harness/files/{preview-url|download-url}?fileToken=<UUID>` 请求预签名地址。不要把读取凭据写入日志。

### 会话临时附件

以下路径相对 `/api/spaces/{spaceId}/sessions/{sessionId}`；`spaceId`、`sessionId`、`receiptId` 都是业务 ID。Web 从登录会话取得操作人，平台核对会话可见性与空间归属，不符返回 404。

- `GET /temp-attachments/{receiptId}/archive` 返回 `{archived: boolean}`。`POST` 同路径保存附件，按会话与回执去重，成功或已有记录都只返回 `{archived: true}`。
- 首次保存须核验回执的环境和工作目录；托管会话按 Thread 实际工作区核对。事务外暂存文件，事务内锁定并复核空间和环境使用资格、会话位置，再锁回执并重查归档。仅首次写入时保留会话文件引用并插入归档记录。完成后删除暂存上传，提交失败也尝试清理。
- `GET /temp-attachments/{receiptId}/archive/download` 按同一会话与回执定位归档，在返回响应及开始写流前各检查一次会话和文件下载权限。读取期限 5 分钟，响应为 `application/octet-stream`，设置 `Content-Disposition: attachment`、`Cache-Control: private, no-store` 和 `X-Content-Type-Options: nosniff`。

## 严格 JSON 与并发契约

[严格 JSON 转换器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/StrictJsonHttpMessageConverter.java)先检查声明的 `Content-Length`，再用有界输入流一次解析为 JSON 树。声明长度或实际读取超过 **32 MiB** 时返回 **413 `validation`**，`detail` 为 `request body is too large`。树解析成功后先查空字符，再查字段是否必填，最后绑定到目标类型。

- **编解码约束**：启用重复键检测、禁止未知字段、禁止标量强转与尾随内容；时间戳通常为 epoch 毫秒（[IDE 备份](../ide/spec.md#视图备份恢复)的 `createdAt` 为 UTC RFC3339Nano 字符串），`Long` 以无前导零非负十进制字符串传输，金额等精确十进制字段按字符串传输，默认省略 `null`（`NON_NULL`），并基于 `@Nullable` 类型注解递归校验必填性。仅用于请求、显式标记 `isRequired = FALSE` 的非空字段允许省略，不接受 `null`，TypeScript 生成 `field?: T`。
- **NUL 拒绝**：请求体 JSON 树中任意字符串值或对象键含 `U+0000` 时返回 **400 `validation`**，`detail` 为完整字段路径加 `must not contain NUL`（与必填校验同一路径格式，例如 `contents[0].text must not contain NUL`、`answer.response.note must not contain NUL`），不静默修改提交内容。`/api/**` 的查询参数值含 `U+0000` 时同样返回 400，`detail` 为参数名加 `must not contain NUL`；路径中的 `%00` 由 Jetty 直接返回 400。内部节点通道不经过这些检查。
- **并发与前置条件**：有版本的平台与协作空间资源写接口使用 `expectedVersion`，版本冲突返回 **409 `version_conflict`**；空间目录按上述实体前置条件处理，不使用树版本。

## 统一错误响应（RFC 9457）

先判断能否写响应。[断连异常解析器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/advice/DisconnectedClientExceptionResolver.java)优先处理客户端断连和已提交响应，不写第二份正文。其他本地 I/O 异常不能仅因是 I/O 错误就当成断连。

[问题响应处理器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/advice/ProblemAdvice.java)返回 `application/problem+json`。必有 `type: about:blank`、本地化 `title`（`en-US` / `zh-CN`）、HTTP `status` 和稳定 `code`。`detail`、`reason` 不为 `null` 时才写入，`errors` 为空时省略。版本冲突的 `errors` 包含 `expectedVersion` 与 `actualVersion`。

### 方法不匹配时的 Allow

| 产生 405 的位置 | 如何确定 `Allow` |
| --- | --- |
| Spring MVC | 仅当状态是 405 且 Spring 的 `ErrorResponse` 提供 `Allow` 时，复制该头的全部值，不自行推算，也不批量复制其他异常头。问题正文仍为 `status: 405`、`code: validation` |
| 独立 IDE 网关 | 网关直接设置，不经过上述转换。静态资源为 `GET, HEAD`，视图引导为 `GET`，会话端点为 `GET, POST` |

例如[HTTP 边界测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/HttpBoundaryConfigurationTest.java)的探针只映射 POST。对它发 GET，应同时断言 405、问题正文和 `Allow: POST`。该探针是测试控制器，不是生产接口。

### 状态与错误码

| `code` | HTTP 状态 | 典型语义 |
| --- | --- | --- |
| `validation` | 400 / 405 / 406 / 413 / 415 / 422 | 参数、Schema、取消操作、媒体类型/方法不匹配或请求体超限校验失败 |
| `unauthorized` | 401 | 未登录或会话失效；集群升级认证失败另按 403 处理 |
| `forbidden` | 403 | 权限不足、非管理员或同源校验失败 |
| `not_found` | 404 | 资源不存在或对当前成员不可见 |
| `version_conflict` / `conflict` / `duplicate` / `in_use` | 409 | CAS 版本冲突、业务态冲突、重名或被引用 |
| `unavailable` | 409 / 503 | 依赖资源不可用（领域异常返回 409，服务级不可用返回 503） |
| `upstream_failed` | 502 / 504 | 上游模型或外部服务失败或超时 |
| `internal` | 500 或未列出的框架状态 | 未预期异常默认 500；框架状态没有专门映射时保留状态 |

### 定位失败原因

- 缺少查询参数时，`detail` 为 `<name> is required`。类型不符为 `<name> has an invalid value`。请求体读取失败时，未知或禁止的字段报 `<path> is not allowed`，其他可定位错误报 `<path> has an invalid value`，无法定位时为 `Failed to read request`。
- 账号控制器的请求体读取失败或 400 `ResponseStatusException` 使用 `INVALID_ARGUMENT`。`ResponseStatusException` 直接包装领域 `CONFLICT` 时采用其原因；框架 409 没有原因时用 `HTTP_CONFLICT`。
- 领域异常的消息会成为 `detail`，抛出时就要保证可公开。未预期的服务端异常记录堆栈，问题正文不带异常消息。

## 安全与网络隔离硬约束

- 系统 `ADMIN` 仅管理账号与全局系统设置，不享有任何协作空间访问或管理特权。
- Server 发起外部出站请求默认拦截私网地址并执行 DNS Pinning。
- 凭据写入与配置同步端点返回 `Cache-Control: no-store`。不得在错误响应、配置查询或运行日志中回显密钥、令牌或原始非法输入。

## 参考文档

- [账号过滤器测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/StudioAccountFilterTest.java)：登录例外、旧标签页、管理员路径与禁止缓存
- [断连集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/advice/DisconnectedClientExceptionResolverIntegrationTest.java)：区分断连、已提交响应与本地 I/O 异常
- [IDE 网关测试](../../../server/ide/src/test/java/fun/fengwk/kkstudio/ide/gateway/IdeGatewayBoundaryJettyTest.java)：核对静态资源方法限制和 `Allow`
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[HTTP 与安全边界](http-boundary.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
