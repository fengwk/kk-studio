# L2 账号、系统设置与配置同步

本篇覆盖 Platform L2 中负责身份认证、全局系统设置与配置迁移的三个核心域（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform) 下的 `account`、`settings` 与 `configsync`）。账号与设置只向下依赖 L1；配置同步单向协调 L2 目录、环境、插件与设置完成导入导出。

## 账号与浏览器会话（`account`）

KK Studio 在 PostgreSQL 中维护内置账号（`studio_user`）与登录会话（`login_session`），不依赖外部账号系统：

- **首次管理员初始化**：空库首次启动通过 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD` 创建首个 `ADMIN`（默认用户名 `kkstudio`，密码 8–128 字符且禁止测试密码 `kkstudio`）。库内已有启用管理员时不覆盖；已有用户但无任何启用管理员时拒绝启动。
- **登录会话 Cookie**：`POST /api/auth/login` 签发 **30 天**随机令牌（数据库仅存 SHA-256 摘要，以小写十六进制 `char(64)` 保存）。HTTPS 使用 `__Host-studio_session`、HTTP 使用 `studio_session`（`HttpOnly`、`SameSite=Strict`、`Path=/`），同协议下出现重名 Cookie 时不采用其中任何令牌，请求按未登录处理（`401`，`reason=NOT_AUTHENTICATED`）。
- **会话吊销规则**：登出只删当前会话。修改密码保留当前会话并吊销其余会话。管理员重置密码或停用账号立即吊销全部会话。
- **停用与恢复**：账号服务锁定目标账号，停用时更新授权代次、删除该账号的登录会话，发布 `studio_account_disabled` 通知与 `UserDisabled` 领域事件。重新启用时记录 `reenabled_at`，发布 `studio_account_enabled` 通知与 `PlatformAccountEnabledEvent`。主动登出、修改密码或管理员改密时发布 `studio_account_logout`。

### 账号恢复与旧执行的授权判定

账号恢复不会重新授权停用前的执行。只有从启用转为停用时，账号才从全局序列取得新的 `authorization_epoch`，表示上一次停用的序号。恢复账号不会把它改回去。即使停用和恢复发生在同一毫秒，平台也能区分前后的执行。

- **连接**记录准入时环境所有者的账号代次。代次不相等时，旧连接失效。
- **回合**记录接纳时全局序列的当前值。复核账号时只比较本回合依赖的账号；任一账号的停用序号大于记录值，旧回合就失权。其他账号停用不会中断它。
- **排期**按触发时间判断是否跳过，账号服务不改写路由或排期闹钟。
- **共享资产状态投影**：对外提供轻量的不可变资产访问态值对象（归属、删除态与所有者启用态），供目录、环境与执行协调层复用。

## 全局系统设置与出站安全策略（`settings`）

全局设置持久化在单行 `system_setting` 表中，通过 `/api/platform/settings` 提供读取、前端编辑 Schema（`GET /schema`）、单条消息的图片数量上限（`GET /image-input`）及基于 `expectedVersion` 的全量乐观锁更新（仅 `ADMIN` 可写）：

| 分组 | 核心配置项 |
| --- | --- |
| `aiRuntime` | 模型 HTTP 重试状态码（默认 `[408,429,500,502,503,504]`）、重试退避、压缩保留 token 与子代理并发限额 |
| `tool` | `maxOutputMib`（默认 **16**，范围 `1–100`）、模型网关忙载重试间隔与部署级默认工具权限规则 |
| `environment` | Daemon 心跳超时 `heartbeatTimeoutMillis`（默认 **60000 ms**，最小 **30000 ms**），决定连接租约时长与调用终态交付恢复窗口 |
| `backendNetwork` | 私网白名单 `allowedPrivateDestinations`（必填，空串表示无白名单；精确主机名或 CIDR）、无认证代理 `proxyUrl` 与 `noProxyHosts`（默认 `localhost,127.*,::1`） |
| `storageMedia` | 上传过期秒数、S3 预签名有效期、图片输入档位（默认 `1080P`）、单请求最多图片数（默认 **20**）与媒体处理超时（`mediaProcessTimeoutMillis`，正整数毫秒，默认 **30000**） |
| `mux` | `stunUrls`（最多 16 个，默认 `stun:stun.cloudflare.com:3478`，空数组禁用公网 STUN）；服务端 X25519 私钥仅内部持有 |
| `advanced` | 浏览器事件队列容量（默认 **512**）等高级运行参数 |

- **提交与跨节点刷新**：写入节点仅在事务提交成功后采用事务内已读回的权威记录。`system_settings_changed` 通知随事务提交投递；收到通知或监听连接重连时，节点回读权威行。快照按版本替换，较旧的记录不能覆盖较新的设置。
- **漏通知恢复**：每个节点复用 PostgreSQL 控制通知监听循环，约每分钟查询一次版本；仅数据库版本较新时读取完整配置。查询失败时保留当前快照，下次检查仍可恢复。运行时使用点读取本地快照。
- **出站私网拦截与 DNS Pinning**：服务端主动请求外部地址前校验 DNS 解析出的全部 IP，默认拦截私网、回环与 link-local 地址（除非命中白名单），并将实际连接固定到本次获准的 IP 防止 DNS 重绑定。保存或导入插件配置前，宿主在事务外解析并检查插件声明的目标，不建立连接；实际发送时重新解析并检查，固定到本次获准的地址。禁用自动重定向。Provider、OpenCLI 与 Mavis API 仅允许直连固定 IP，命中代理时提示加入 `noProxyHosts`。
- **部署级进程启动参数**：除在线设置外，后台任务分发（`kk-studio.harness.dispatcher`）、本机并发准入（`execution-admission`）、Worker 开关（`runtime`）、S3/清理/媒体探针（`storage.*`）、插件刷新与资源端口（`plugins`）及集群地址与 TLS（`cluster`）通过进程启动配置文件管理。

## 配置同步（`configsync`）

挂载于 `/api/me/config-sync`，始终限定为当前登录用户资产，全部响应强制 `Cache-Control: no-store`：

- **个人配置导出（`kk-studio-user-config-v1`）**：在单一只读快照事务中按业务名称导出 YAML。选择 Agent 时递归补齐子代理、绑定环境、模型与 Provider 等依赖；插件按插件 ID 独立选择。**绝不导出**内部 UUID、运行态、Provider 密钥、Environment 注册令牌、MCP 秘密或插件凭据。
- **Agent 引用写法**：子代理列表中的 Agent 引用，裸名称只指向没有绑定环境的 Agent；绑定环境的 Agent 必须写成 `{name, environment}`。引用的 Agent 不存在时，该条目列入 `skipped`，`reason` 写明引用名称。
- **两步预检与确认导入**：先调用 `/check-import` 在只读快照上归类 `created`、`conflicts`、`skipped` 与 `credentialsRequired`，再由用户确认提交 `/import`。同名冲突默认不覆盖（需显式 `keepExisting: true` 与精确冲突清单），存在跳过项需显式 `allowPartial: true`。插件只导入和导出按 Schema 校验的普通配置。提交前，宿主在事务外解析并检查启用插件声明的出站目标，不连接目标，再以原子事务提交整批导入。
- **管理员系统设置迁移（`kk-studio-system-settings-v1`）**：通过管理员独立端点 `/api/platform/config-sync/system-settings` 导入导出，始终剔除 `backendNetwork`，保留目标部署环境的本地出站策略。
- **YAML 边界**：配置同步 YAML 中任意字符串值或键名含 U+0000 时，解析阶段按配置校验错误拒绝并报告字段路径，不进入导入写库。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
