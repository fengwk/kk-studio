# L2 账号、系统设置与配置同步

账号决定谁能登录，系统设置决定整个部署如何运行，配置同步则让用户按名称导出和导入自己的资产。三者分别位于 [Platform](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform) 的 `account`、`settings` 与 `configsync`。个人导入不会修改全局设置，管理员另有独立入口。

## 账号与浏览器会话（`account`）

KK Studio 在 PostgreSQL 中维护内置账号（`user_account`）与登录会话（`user_login_session`），不依赖外部账号系统：

- **首次管理员初始化**：空库首次启动通过 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD` 创建首个 `ADMIN`（默认用户名 `kkstudio`，密码 8–128 字符且禁止测试密码 `kkstudio`）。库内已有启用管理员时不覆盖；已有用户但无任何启用管理员时拒绝启动。
- **登录**：`POST /api/auth/login` 凭据无效时返回 `401 INVALID_CREDENTIALS`。成功时以 `Set-Cookie` 签发有效期 30 天的随机令牌，数据库只存 SHA-256 摘要。HTTPS 使用 `__Host-studio_session`、HTTP 使用 `studio_session`，均设 `HttpOnly`、`SameSite=Strict`、`Path=/`。选中的 Cookie 名重复出现时按未登录处理。

### 请求如何绑定登录账号

写请求和实时 WebSocket 握手须声明精确同源的 `Origin`，否则返回 `403 INVALID_ORIGIN`。除登录外，浏览器写请求用 `X-Studio-Account` 声明十进制账号 ID，必须与 Cookie 身份相同。

自动化登录带 `X-Studio-Client: automation` 签发以 `automation.` 开头的 Cookie 令牌，前缀计入摘要，不能事后添加；这类会话可省略账号头，但仍检查同源，若带账号头也必须匹配。

会话失效或账号不匹配返回 `401 NOT_AUTHENTICATED`，应重新登录或用当前账号刷新页面。实时连接绑定握手时的账号和会话，不能随页面 Cookie 切换身份。规则见[HTTP 边界规格](../web/http-boundary-spec.md#认证与角色路径规则)。

### 哪些操作会吊销会话

- **个人操作**：`GET /api/auth/me` 查看当前账号。`POST /api/auth/logout` 只删除当前会话。`PUT /api/auth/password` 校验当前密码，错误时返回 `WRONG_PASSWORD`；修改成功保留当前会话，吊销其余会话。
- **管理员操作**：`GET/POST /api/users` 列出或创建账号，`PATCH /api/users/{id}` 修改账号。用户名重复返回 `409 USERNAME_EXISTS`，停用或降级最后一个启用的管理员返回 `409 LAST_ADMIN`。重置密码或停用账号会吊销目标账号全部会话。

管理员修改账号时，[账号服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/StudioAccountService.java)先串行化管理员变更，再锁定目标账号，检查是否会移除最后一位启用的管理员。停用时更新授权代次，发布 `studio_account_disabled` 通知与 `UserDisabled` 事件。重新启用时记录 `reenabled_at`，发布 `studio_account_enabled` 通知与 `PlatformAccountEnabledEvent`。主动登出、修改密码或管理员改密时，按被吊销的会话发布 `studio_account_logout`。改密后的会话范围见[密码吊销集成测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/account/StudioAccountPasswordRevocationPostgresIntegrationTest.java)。

### 账号恢复与旧执行的授权判定

停用和恢复对登录、连接与执行有不同影响。仅启用转停用时，[账号持久化](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/StudioAccountRepository.java)从 `account_disable_sequence` 取得新的 `authorization_epoch`。恢复不回退该值，也不恢复已吊销的登录会话。

- **连接**记录准入时环境所有者的账号代次。代次不相等时，旧连接失效。
- **回合**复核发起人、Agent 所有者与环境所有者当前是否启用，以及成员、委派和直接共享关系。若复核前已恢复，单凭过去的停用不判失权；已停止的回合不会自动重启。
- **定时任务**跳过触发时间不晚于账号恢复时间的执行，账号服务不改写路由或定时任务闹钟。
- **共享资产**：目录、环境和执行协调层按资产归属、删除状态及所有者是否启用判断可用性。

## 部署身份

每个部署的 `system_identity` 单行独立保存部署 UUID 和 Server 的 Noise 静态密钥。首次启动写入并回读权威值，同库节点共用；系统设置的保存、重置和配置同步不改变该值。登录后可在 `GET /api/auth/deployment` 读取 `deploymentId`，绑定和注册确认也传递该 ID。它只用于划分部署作用域，不能证明账号、卡片或文件访问权。私钥不经设置接口和配置导出传输；轮换须重启各节点并重新绑定 Daemon。

## 全局系统设置与出站安全策略（`settings`）

普通登录用户只能通过 `GET /api/platform/settings/image-input` 读取 `maxImagesPerRequest`。读取完整设置（`GET /api/platform/settings`）、获取编辑表单定义（同路径下 `GET /schema`）和全量更新（`PUT`）都要求 `ADMIN`，否则返回 `403 ADMIN_REQUIRED`。更新必须带 `expectedVersion` 和下列七个分组，版本冲突时应重新读取并核对差异，不能直接覆盖。

| 分组 | 核心配置项 |
| --- | --- |
| `aiRuntime` | 模型 HTTP 重试状态码（默认 `[408,429,500,502,503,504]`）、重试退避、压缩保留 token、子代理并发限额与 `jobWaitReminderMinutes`（默认 15，最小 0，0 禁用） |
| `tool` | `maxOutputMib`（默认 16，范围 1–100，限制单次工具实际返回给 Studio 的内容大小，不限制落盘至 Temp 的原始输出总量）、工具网关过载重试间隔和有序权限规则（`allow`、`ask`、`deny`）。默认 `write`、`edit`、`shell` 各有一条匹配 `*` 的 `ask` 规则 |
| `environment` | Daemon 心跳超时 `heartbeatTimeoutMillis`（默认 60000 ms，最小 30000 ms），决定连接租约时长与调用终态交付恢复窗口 |
| `backendNetwork` | 私网白名单 `allowedPrivateDestinations`（必填，空串表示无白名单；精确主机名或 CIDR）、无认证代理 `proxyUrl` 与 `noProxyHosts`（默认 `localhost,127.*,::1`） |
| `storageMedia` | 上传有效期（`uploadExpiresSeconds`，默认 86400 秒，范围 1–2147483647 秒）、S3 预签名有效期（默认值与上限均为正秒数，默认值不得超过上限）、缩略图尺寸与质量、默认图片档位（`1080P`）、单请求最多图片数（默认 20）与媒体处理超时（`mediaProcessTimeoutMillis`，正整数毫秒，默认 30000） |
| `mux` | `daemonUdpPort`（默认 0，范围 0–65535，0 由宿主选择 UDP 端口）、`stunUrls`（最多 16 个，默认 `stun:stun.cloudflare.com:3478`，空数组禁用公网 STUN）。这两项配置直连的网络发现，不授予访问权 |
| `advanced` | 浏览器事件队列容量（默认 512）等高级运行参数 |

**P2P 设置**：直连建不起来时仍使用中继。浏览器 IDE 在 STUN 列表为空时不取得 P2P 配置；环境间操作在 STUN 列表为空且 UDP 端口为 `0` 时不下发 P2P 配置。

### 从表单到运行时：上传有效期

1. [表单定义](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/StorageMediaSettingsSchema.java)与[设置对象](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/SystemSettings.java)共用上传秒数上限。即使绕过表单，提交 `2147483648` 也会在访问仓储前失败；`2147483647` 合法。边界和回滚行为见 [SystemSettingsServiceTest](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/settings/SystemSettingsServiceTest.java)。
2. [上传清理服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageUploadExpiryService.java)扫描时取一次有效期，认领前再取一次，在事务中重读记录并复查。创建时间不晚于「当前时间减有效期」即过期。因此调短设置也会影响已有上传；已经开始清理的记录不会因调长设置而重新等待过期。

### 设置何时生效

全局设置存于 `system_setting` 单行。保存与导入先锁定该行并核对版本，即使内容相同也拒绝过期版本。版本匹配且归一化内容相同时，不更新时间、递增版本或发送通知。

写入节点仅在事务提交成功后采用事务内读回的记录。`system_settings_changed` 通知随事务提交投递；其他节点收到通知或监听连接重连时回读该行。运行时使用本地快照，旧版本不能覆盖新版本。工具预检按本次取得的快照匹配权限，路径规则的编译结果只在该快照内复用。

为避免漏通知导致长期不一致，各节点通过 PostgreSQL 通知监听循环约每分钟查询一次版本，仅数据库版本较新时读取完整配置。查询失败时保留当前快照，等待下次检查。

**出站请求如何受限？** Server 检查 DNS 解析出的全部 IP，默认拦截私网、回环与链路本地地址，除非命中白名单。保存或导入插件配置前，宿主在事务外解析并检查插件声明的目标，不建立连接。实际发送时重新检查，并固定连接到本次获准的 IP，防止 DNS 重绑定。禁用自动重定向。Provider、OpenCLI 与 Mavis API 只允许直连，命中代理时提示加入 `noProxyHosts`。

**哪些参数由部署控制？** 后台任务分发（`kk-studio.harness.dispatcher`）、本机并发准入（`execution-admission`）、Worker 开关（`runtime`）、S3、清理与媒体探针（`storage.*`）、插件刷新与资源端口（`plugins`）、IDE Origin（`ide.origin`）及集群地址与 TLS（`cluster`）通过进程启动配置管理。

### 工具权限与执行期 CLI

Server 对 Builtin 工具读取 `tool.permission` 快照，先匹配 `*` 键下的全局规则，再匹配工具名下的规则。普通候选和绝对文件路径按最后一条匹配决定；命令会按可识别的段检查，已匹配的 `deny` 不被后续规则抵消，识别为需原样审批的命令不会仅凭 `allow` 放行。路径规则匹配宿主根坐标，不使用 Server 本机目录，也不代替宿主的实际路径校验。Builtin Direct Tool 由 Server 调用账号当前可用的插件工具，也经过工具权限预检；内核的 Job 工具不走这组匹配规则。

执行期 `kk-cli` 使用 Daemon 注入的短期 IPC 句柄。转给 Server 的业务操作按实际执行用户和有效目标空间走同一业务授权，不从 Shell 审批继承权限。允许代办其他执行的审批不等于允许当前执行自批。删除等高风险 CLI 操作另需登录用户在 Web 确认；系统 `ADMIN` 不代替空间 Owner。

### Job 等待提醒

Builtin 回合结束且分支进入 `WAITING` 时，内核按进入等待时的配置登记一次持久任务。到期先复核回合、授权与等待状态，仍有直接运行中的 Job 才写入非终态 `JOB_WAIT_REMINDER`；完成结果另由 `JOB_RESULT` 交付。设置为 `0` 不安排新提醒，到期处理也会复核是否已禁用；修改为另一个正值不重排已登记的到期时间。提醒不是运行超时、重试次数或软预算，不取消 Job。

## 配置同步（`configsync`）

个人配置接口以 `/api/me/config-sync` 为前缀，只处理当前登录用户的资产，响应设 `Cache-Control: no-store`。文件格式为 `kk-studio-user-config-v1`。

1. **选取和导出**：`GET` 列出可选项，`POST /export` 在只读快照中按业务名称生成 YAML。选择 Agent 会递归补齐子代理、环境、模型与 Provider，插件按 ID 单独选择。文件不交换内部业务编号、部署身份、运行态、Provider 密钥、环境注册令牌、MCP 秘密或插件凭据。插件只交换符合其 Schema 的普通配置。
2. **预检**：`POST /check-import` 列出拟创建项 `created`、冲突 `conflicts`、跳过项 `skipped` 和需补凭据的条目 `credentialsRequired`。预检不锁定目标目录。
3. **确认**：`POST /import` 重新核对冲突。存在冲突时必须指定 `keepExisting: true`，保留已有配置；`confirmedConflicts` 必须与当前冲突集合一致，否则返回 `409 CONFIG_SYNC_CONFLICTS`。另有跳过项时必须指定 `allowPartial: true`。

[同步服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/ConfigSyncService.java)在核对冲突后重新规划，宿主在事务外检查启用插件的出站目标。确认保留的冲突也会出现在结果的 `skipped` 中，但单凭这些冲突不要求 `allowPartial`。

有待写入项时，[导入服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/ConfigSyncApplier.java)在同一事务内取得共用的 PostgreSQL 咨询锁，先锁定依赖的已有 Agent，再处理 Provider、模型、技能包、MCP、环境、Agent 和插件配置。即使两次导入只创建新资产，写入阶段也会[串行执行](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/configsync/ConfigSyncImportLockPostgresIntegrationTest.java)。

### Agent 与技能如何按名称匹配

- 内置 Agent 用名称标识。本地 Agent 的选择、排序和冲突判断使用「环境名/Agent 名称」，定义中的 `environmentName` 在导入环境后解析为 ID。子代理引用写裸名称只匹配内置 Agent，本地 Agent 必须写 `{name, environment}`。缺少子代理时，引用它的条目列入 `skipped`，`reason` 指明缺失名称。
- 已删除环境上的本地 Agent 及直接或间接依赖它的父 Agent 不进入可选清单，全选也不会导出。显式请求这些条目返回 `AGENT_ENVIRONMENT_UNAVAILABLE`，需先重新绑定环境。不会改用同名内置 Agent。
- 两种 Agent [导出时](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/ConfigSyncExporter.java)都写入 `cliPermissions`，即使只有 `READ`。导入新 Agent 时，省略该字段默认仅 `READ`，`[]` 表示无权限。共享关系与受领人的选择不随文件迁移；[保留同名 Agent](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/configsync/ConfigSyncAssetsPostgresIntegrationTest.java)也不会用文件里的权限覆盖现值。
- 环境以 `mcpServerNames` 和 `skillPackageNames` 有序引用本人资产，名称不能重复、空白或带首尾空白。导出环境一并纳入这些依赖。`variablesRequired` 标识需要补配普通变量，不传变量值。`mcpServers` 只带 `name` 与公开 `config`。
- `skillPackages` 交换 `name`、`description`、`repository`、`branch`、`commitId` 和 `includePatterns`，不含令牌、包变量和文件。实际导入在事务外重新读取并暂存待创建的包；仓库不可读或提交不一致不能以部分导入绕过。环境、MCP 和包定义拒绝不支持的字段。

### 管理员系统设置与 YAML 限制

管理员在 `/api/platform/config-sync/system-settings` 下调用 `POST /export` 或 `POST /import`，格式为 `kk-studio-system-settings-v1`。同步服务在读取设置或解析 YAML 前验证管理员身份，非管理员返回 `403 ADMIN_REQUIRED`。导出排除 `backendNetwork`；导入文件含此分组会被拒绝。写入时使用目标部署的出站设置和当前版本号。

两种 YAML 的字符串长度上限为 8,388,608 个 UTF-16 代码单元，嵌套深度上限为 64。拒绝重复键、递归键和集合别名。键名或字符串值含 U+0000 时在解析阶段报告字段路径，不写入数据库。

## 参考文档

- [Platform 数据模型](data-model.md)：账号、登录会话、授权代次和系统设置的字段与约束

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
