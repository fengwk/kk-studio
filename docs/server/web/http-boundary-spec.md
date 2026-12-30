# HTTP 与安全边界规格

排查 HTTP 请求被拒时，先核对请求发往主站还是 IDE 站点，再检查请求来源、登录身份和角色。通过这些检查并不授予空间成员资格。浏览器可调用的路由和数据类型见从 Server 接口生成的 [`contracts.ts`](../../../client/web/src/shared/api/generated/contracts.ts)。

## Servlet Filter 顺序与放行契约

| 顺序 | 边界层 | 生效范围与精确规则 |
| --- | --- | --- |
| `HIGHEST_PRECEDENCE + 10` | IDE 源隔离（`REQUEST, ERROR`，归属 IDE 模块） | 独立 IDE 源仅服务 Server 内嵌 `ide-static/` 的 `/ide-static/<ver>/lib/vscode/**`（1 年 `immutable` 本地直出）并代理 `/ide/{environmentId}/{viewId}/**` 至目标 Environment，拒绝其余路径与 WS 升级（404）；主站源拒绝 `/ide/**` 与 `/ide-static/**`（404） |
| `HIGHEST_PRECEDENCE + 10` | Frontend 编译产物托管（`classpath:/static/`） | 对入口页外壳路由（GET 前端子路由及 HEAD `/`、`/index.html`）返回 `Cache-Control: no-cache`；对带哈希的 `/assets/**` 返回 `max-age=31536000, public, immutable`；前端路由回落要求路径末段不含扩展名，并排除 `/api/`、`/actuator/`、`/ws/`、`/ide/`、`/internal/` |
| `HIGHEST_PRECEDENCE + 20` | 账号、同源与角色门禁 | 全部 `/api/**` 设置 `Cache-Control: no-store`；依次执行宿主脚本与绑定路径放行 → 精确 `Origin` 校验 → LoginSession Cookie 认证 → 预期账号核对 → 管理员路径检查 |

### 认证与角色路径规则

[账号过滤器](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/StudioAccountFilter.java)按下列顺序处理。已放行的请求不进入后续步骤。

1. **宿主安装与绑定**：`POST /api/daemon/bind` 与 `GET/HEAD /api/platform/environments/{environmentId}/(install|uninstall)-script`（`environmentId` 为规范正十进制）不检查浏览器 `Origin` 和登录 Cookie。绑定接口仍须核验一次性绑定码。
2. **精确 `Origin` 校验**：`/ws/client` 及剩余非 `GET/HEAD` 的 `/api/**` 请求都要检查，包括登录。须恰有一个 `Origin`，协议和主机忽略大小写、有效端口须与请求一致，不能带用户信息、路径、查询串或片段。不符返回 **403**（`code=forbidden`，`reason=INVALID_ORIGIN`）。
3. **会话认证**：`POST /api/auth/login` 通过来源检查后进入登录处理。其余 `/api/**` 与 `/ws/client` 要求有效登录 Cookie，失败返回 **401**（`code=unauthorized`，`reason=NOT_AUTHENTICATED`）。
4. **预期账号核对**：请求头 `X-Studio-Account` 携带页面所属账号的规范正十进制 ID，防止多个标签页共用 Cookie 时，旧页面以新账号写入。只要携带就须恰有一个且等于当前登录账号。浏览器会话的非 `GET/HEAD` 请求必须携带；只读请求、`/ws/client` 和自动化会话可以省略。不符同样返回 **401 NOT_AUTHENTICATED**。该请求头只用于核对，不授予权限。
5. **管理员门禁（`ADMIN`）**：`/api/users/**`、`/api/admin/**` 及 `/api/platform/**` 要求 `ADMIN` 角色（失败返回 **403**（`code=forbidden`，`reason=ADMIN_REQUIRED`）），以下个人作用域与只读目录路径除外：
   - 个人作用域：`/api/platform/{environments,storage/uploads,providers,models,agents,skill-repositories}/**`
   - 只读目录与设置：`GET/HEAD /api/platform/{settings/image-input,tools,model-catalog}`

## 部署标识与业务身份

- `GET /api/auth/deployment` 要求登录，返回 `{deploymentId}`；值是数据库 `system_identity.deployment_id` 的规范 UUID。同一数据库的节点使用同一值；该字段不代替账号、登录 Cookie、Daemon 注册令牌或集群节点 UUID。
- 用户、空间、分组、会话、Thread、环境、上传和临时回执等业务 ID 使用规范正十进制字符串（不超过有符号 64 位上限），不作为 JSON 数字发送。路径和查询参数同样使用十进制文本。版本和计数可为 `"0"` 的规则不适用于实体 ID。部署 ID、请求幂等键、节点、Daemon 实例、路由代次、IDE 视图和正式文件凭据仍是各自独立的 UUID。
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
| `/api/platform/**`、`/api/me/**`、`/api/daemon/bind` | Platform 资产与设置域 | Provider/Model/Agent 目录、技能库、Environment 管理与绑定、上传、系统设置、插件与配置同步 |
| `/api/harness/**` | Platform 执行适配层 | 会话历史、线程控制、回合提交、交互审批、资源访问与调试 |
| `/api/chat-spaces/**` | ChatSpace 产品 | 空间、成员、资产共享、目录树、附件归档与定时排期 |
| `/api/ide/**`、`/ide-static/**`、`/ide/{envId}/{viewId}/**` | IDE 产品 | 视图管理 API；独立 IDE Origin 下 `/ide-static/**` 本地直出 VS Code 核心静态文件，`/ide/**` 代理至目标 Environment |

### 空间目录与 Trash

以下路径相对 `/api/chat-spaces/{spaceId}`。`GET /tree` 返回当前成员可见的 `{groups, sessions}`，不包含 Trash，不使用目录版本。成员在可写空间内用以下前置条件修改目录；根父级在 JSON 请求中表示为 `null`。

| 接口 | 并发条件 |
| --- | --- |
| `PATCH /groups/{groupId}`、`PATCH /sessions/{id}` | 分别提交 `name` 与 `expectedName`、`title` 与 `expectedTitle`。已是目标名称时视为成功；否则核对原值 |
| `PUT /groups/{groupId}/position`、`PUT /sessions/{id}/position` | 分别提交 `parentId` 与 `expectedParentId`、`groupId` 与 `expectedGroupId`；`beforeId` / `afterId` 至多一个且必须是目标父级下的同类兄弟；不指定则放到末尾 |
| `DELETE /groups/{groupId}` | 不带目录版本；有子分组、会话或排期目标时返回 409 `GROUP_NOT_EMPTY` |
| `DELETE /sessions/{id}` | 查询参数 `expectedGroupId` 为 `root` 或原分组 ID；满足会话删除范围约束后移入 Trash |

原值不符或位置参照失效返回 **409 `conflict`**（`DIRECTORY_CHANGED` 或 `DIRECTORY_ANCHOR_CHANGED`），回读目录后再提交。Trash 查询、恢复和永久删除均要求空间 Owner，不可用系统 `ADMIN` 替代；非成员收到 404，普通成员收到 **403 `CHAT_SPACE_OWNER_REQUIRED`**。归档空间可查询 Trash，但不能恢复或永久删除。

- `GET /trash?from={sessionId}&limit={limit}` 按位置分页；`from` 可省，若提供则必须仍在当前 Trash。`limit` 默认 20，范围 1–100。每项为 `{sessionId, title, position}`。
- `POST /trash/{id}/restore` 必带 `parentId`（可为 `null`），恢复到指定父级末尾，返回 204。
- `POST /trash/{id}/delete-confirmation` 返回 `{confirmation, sessions, threads}`。`DELETE /trash/{id}` 必须带 `Trash-Confirmation` UUID 请求头。确认绑定空间、账号、会话及删除范围；重取确认替换原凭据；凭据不符或范围变化返回 409 `TRASH_CONFIRMATION_REQUIRED`，须重新预览确认。执行期 CLI 可查看删除范围，但不能代表用户签发确认。

### 正式文件

`resource://files/<UUID>` 的 UUID 是可分享的读取凭据 `fileToken`，不是内部 Blob ID；`blob-upload:<正十进制 ID>` 是上传引用，不是读取凭据。已登录的调用方可用 `GET /api/harness/files?fileToken=<UUID>` 预览，`download=true` 改为附件下载。凭据不存在或被撤销返回 404；开始读流前重新认证同一账号并核对凭据，读取期限 5 分钟。也可通过 `POST /api/harness/files/{preview-url|download-url}?fileToken=<UUID>` 请求预签名地址。不要把读取凭据写入日志。

### 会话临时附件

以下路径相对 `/api/chat-spaces/{spaceId}/sessions/{sessionId}`；`spaceId`、`sessionId`、`receiptId` 都是业务 ID。Web 从登录会话取得操作人，平台核对会话可见性与空间归属，不符返回 404。

- `GET /temp-attachments/{receiptId}/archive` 返回 `{archived: boolean}`。`POST` 同路径保存附件，按会话与回执去重，成功或已有记录都只返回 `{archived: true}`。
- 首次保存须核验回执的环境和工作目录；托管会话按 Thread 实际工作区核对。事务外暂存文件，事务内锁定并复核空间和环境使用资格、会话位置，再锁回执并重查归档。仅首次写入时保留会话文件引用并插入归档记录。完成后删除暂存上传，提交失败也尝试清理。
- `GET /temp-attachments/{receiptId}/archive/download` 按同一会话与回执定位归档，在返回响应及开始写流前各检查一次会话和文件下载权限。读取期限 5 分钟，响应为 `application/octet-stream`，设置 `Content-Disposition: attachment`、`Cache-Control: private, no-store` 和 `X-Content-Type-Options: nosniff`。

## 严格 JSON 与并发契约

- **载荷上限**：公开 JSON 请求单次有界流式解析上限 **32 MiB**；超限返回 **413 `validation`** 固定文案且不回显输入。
- **编解码约束**：启用重复键检测、禁止未知字段、禁止标量强转与尾随内容；时间戳统一 epoch 毫秒，`Long` 以无前导零非负十进制字符串传输，金额等精确十进制字段按字符串传输，默认省略 `null`（`NON_NULL`），并基于 `@Nullable` 类型注解递归校验必填性。
- **NUL 拒绝**：请求体 JSON 树中任意字符串值或对象键含 `U+0000` 时返回 **400 `validation`**，`detail` 为完整字段路径加 `must not contain NUL`（与必填校验同一路径格式，例如 `contents[0].text must not contain NUL`、`answer.response.note must not contain NUL`），不静默修改提交内容。`/api/**` 的查询参数值含 `U+0000` 时同样返回 400，`detail` 为参数名加 `must not contain NUL`；路径中的 `%00` 由 Jetty 直接返回 400。内部节点通道不经过这些检查。
- **并发与前置条件**：有版本的平台与协作空间资源写接口使用 `expectedVersion`，版本冲突返回 **409 `version_conflict`**；空间目录按上述实体前置条件处理，不使用树版本。

## 统一错误响应（RFC 9457）

接口异常处理器返回 `application/problem+json`，包含本地化 `title`（`en-US` / `zh-CN`）、HTTP `status`、稳定 `code` 和脱敏 `detail`。`reason` 有值时才返回，`errors` 为空时省略。发生版本冲突时，`errors` 提供 `expectedVersion` 与 `actualVersion`。

| `code` | HTTP 状态 | 典型语义 |
| --- | --- | --- |
| `validation` | 400 / 405 / 406 / 413 / 415 / 422 | 参数、Schema、取消操作、媒体类型/方法不匹配或请求体超限校验失败 |
| `unauthorized` | 401 | 未登录或会话失效；集群升级认证失败另按 403 处理 |
| `forbidden` | 403 | 权限不足、非管理员或同源校验失败 |
| `not_found` | 404 | 资源不存在或对当前成员不可见 |
| `version_conflict` / `conflict` / `duplicate` / `in_use` | 409 | CAS 版本冲突、业务态冲突、重名或被引用 |
| `unavailable` | 409 / 503 | 依赖资源不可用（领域异常返回 409，服务级不可用返回 503） |
| `upstream_failed` | 502 / 504 | 上游模型或外部服务失败或超时 |
| `internal` | 500 | 未预期内部错误 |

## 安全与网络隔离硬约束

- 系统 `ADMIN` 仅管理账号与全局系统设置，不享有任何协作空间访问或管理特权。
- Server 发起外部出站请求默认拦截私网地址并执行 DNS Pinning。
- 凭据写入与配置同步端点返回 `Cache-Control: no-store`。不得在错误响应、配置查询或运行日志中回显密钥、令牌或原始非法输入。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[HTTP 与安全边界](http-boundary.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
