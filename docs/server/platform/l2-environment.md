# L2 受管环境

创建执行环境（Environment）卡片只是在 Server 保存配置。宿主机上的 Daemon 兑换绑定码、建立连接并就绪后，Server 才能把请求发到该环境。断线会使路由失效，卡片和宿主工作目录仍可保留。

[环境服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment)管理卡片和路由，[`platform-daemon-server`](../../../server/platform/daemon-server/pom.xml) 处理与 Daemon 的通信。

## 卡片模型与直接删除流程

每张 `Environment` 归创建用户所有（系统管理员无额外特权）。名称创建后不可修改。环境号是部署内稳定的正整数，以正十进制字符串对外传输，用于连接路由和任务亲和性；宿主机按 `<deploymentId>.<environmentId>` 区分不同部署的卡片。部分唯一索引（`where deleted_at is null`）保证未删除卡片在个人名下名称唯一。

**并发修改怎么处理？** [卡片服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentService.java)更新配置时先锁定所选的 MCP 服务和技能包，再锁卡片；签发绑定码或删除不需要先锁所选资产。三者都只锁本人名下未删除的卡片（找不到返回 `404`），再比较 `expectedVersion`。不匹配时[错误响应](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/advice/ProblemAdvice.java)为 `409`，`code` 是 `version_conflict`，`errors` 包含 `expectedVersion` 和 `actualVersion`。应重新读取卡片并核对变更。

配置更新和成功兑换绑定码都会增加版本；仅签发不增加，因此同版本连续签发时只有最后一次的码有效。

调用 `DELETE /api/platform/environments/{id}?expectedVersion=` 通过版本检查后，才判断能否删除：

```mermaid
---
title: 卡片删除
---
flowchart TD
  Online{"连接仍在线？"} -->|是| Reject["拒绝删除"]
  Online -->|否| Work{"任务仍依赖环境？"}
  Work -->|是| Soft["软删除"]
  Work -->|否| SP["设保存点<br>尝试物理删除"]
  SP -->|外键冲突| Roll["回滚到保存点"] --> Soft
  SP -->|成功| Phys["移除卡片行"]
```

租约有效的 `CONNECTING` 和 `READY` 都返回 `409`（`reason = ENVIRONMENT_ONLINE`），须先断开。离线后，[删除事务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentRepository.java)先通过 Work 只读接口查 `durable_work.route_key`，因为它没有环境外键。尝试物理删除时，只有历史会话、定时任务、临时上传等导致的外键冲突（`23503`）才转软删除。

两种删除都返回 `204`。软删除保留行，清空注册令牌摘要、绑定码摘要与期限，隐藏卡片并释放名称。事务内登记 `environment_deleted` 通知并发布环境失效事件；尝试删除前在同一事务清除直接共享、MCP 与技能包绑定，软删除也不保留这些关系。提交后断开残留连接、通知 IDE，监听器暂停定时任务并停止失权运行。

## 在线路由租约、账号停用与宿主配置

**卡片所有者是用户，连接持有者是 Server 节点。** `environment_connection` 每个环境最多一行，`cluster_node_id` 标识持有节点。该行还记录 Daemon 实例 ID、Noise 公钥、版本与宿主信息。以下三个值分别防止不同的并发冲突：

| 标识 | 何时检查 |
| --- | --- |
| 路由代次 `route_generation` | [连接准入](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/registry/EnvironmentLeaseAdmission.java)时，预期代次必须匹配现有行；无记录时预期值须为空。成功后生成新代次，迟到的准入不能覆盖它。 |
| 租约令牌 `lease_token` | 每次准入重新生成。就绪、心跳和断开都核对环境 ID、节点 ID 和令牌，旧连接不能续租或释放新连接。 |
| 账号授权代次 `owner_authorization_epoch` | 准入时在所有者账号共享锁下记录账号的 `authorization_epoch`。路由与续租要求账号启用且两值相等。 |

### 连接与重连

卡片不存在、已删除或注册凭据无效时拒绝准入（`Rejected`）。凭据有效但所有者停用时返回 `RetryLater`。账号启用后，预期路由代次不匹配会被拒绝；匹配但原租约仍有效且账号代次未变时返回 `RetryLater`。准入成功先进入 `CONNECTING`，就绪后转为 `READY`。

正常断开立即释放租约，不留重连宽限期，保留最近一次就绪的宿主信息。若节点失联未释放，单凭节点租约到期不能抢占仍有效的连接。账号停用则会改变账号代次，即使同一毫秒内恢复，原连接也不能继续使用。停用不删除绑定或注册凭据，恢复后 Daemon 可用原凭据重新准入，无需等旧租约到期。各节点收到通知后复核并关闭失效连接；通知丢失时由重新订阅和心跳复核。

### 请求发往哪里

[环境路由查询](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/registry/EnvironmentOwnerRoutes.java)在同一条 SQL 中读取连接并左连节点。卡片必须未删除，账号检查通过，连接的 `lease_until` 必须晚于数据库语句开始时间。执行、IDE 和升级要求 `READY`，只有查询运行快照也接受 `CONNECTING`。

- 本机连接无需节点注册记录。转发到其他节点还要求已配置跨节点路由、目标节点租约有效且内部地址可用。查询运行态或启动升级找不到路由、跨节点传输失败或超时时返回 `409 ENVIRONMENT_UNAVAILABLE`。查询运行态限时 5 秒，启动升级限时 15 秒（发布信息探测 10 秒，另留 5 秒给准入、发送与响应）。这不是安装时限。升级请求超时不证明目标节点没有接到命令，先查运行快照再决定是否重试。
- 普通心跳续租并更新 `last_seen_at` 和 `updated_at`，不发 `environment_changed`。状态或配置错误变化会触发通知，租约自然到期则不会。释放时活跃时间按租约边界截断，不能用记录更新时间判断在线状态。

### 配置与跨节点调用

卡片的备注与 Daemon 配置分别存储在 `description` 和 `config`。所有者调用 `PUT /api/platform/environments/{id}` 时必须提交 `expectedVersion`、`daemonConfig`、`relayOnly`、`mcpServerIds` 和 `skillPackageIds`。后两项创建时可省略，更新时传 `[]` 表示清空对应绑定，不能省略。先通过[请求校验](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/configsync/EnvironmentCardConfigIntegrationTest.java)才检查版本。

`relayOnly` 为 `true` 时，非所有者不能使用受此策略检查的文件直连和环境间直连，仍可使用中继；涉及两张卡片的直连分别检查源和目标。它不改变执行权、管理权或连接租约。

- **热配置与密钥补丁**：卡片支持在线编辑备注、Bash 路径、代理、全局规则路径、普通变量与 Local Agent 并发上限（`version` 同时作乐观锁与配置版本）。`variables` 按键提交 `KEEP`、`SET`、`CLEAR`，读取只返回配置状态。
- **有序绑定**：创建和更新以 `mcpServerIds`、`skillPackageIds` 提交完整列表，分别按 ID 升序共享锁定本人的 MCP 服务和技能包，再写卡片与选择顺序。拒绝重复或非正十进制 ID，找不到本人资产报 `404`。普通变量可被包变量覆盖，同名时后选的包优先，系统保留变量优先级最高。MCP 进程不继承技能包变量或其他服务的私有变量。
- **环境 MCP 服务目录**：`/api/platform/mcp-servers` 支持 `GET` 列表、`POST {name,config,secretPatch?}` 创建；`/{mcpServerId}` 支持 `GET`、`PUT`（另带 `expectedVersion`）和 `DELETE ?expectedVersion=`。`secretPatch` 单独修改环境变量与请求头，读取只给出 `env.<key>`、`headers.<key>` 配置状态。更新同步刷新引用环境的配置，仍有引用时删除报 `409 MCP_SERVER_IN_USE`。借用环境可运行其服务，但不获得目录管理权。这些服务由 Daemon 执行；`kk-cli mcp` 列表中以 `user:` 开头的服务来自执行人自己的插件，由 Server 执行。
- **宿主准备与事务外跨节点路由**：宿主准备（目录与运行时等）及目录列表、技能/规则发现等宿主查询由持有连接的节点执行；请求落在其他节点时，通过环境 RPC 转交；运行态与更新查询也由受管环境域按节点路由。所有远程等待都在数据库事务外完成，避免占住连接池。
- **Daemon Grant 节点 RPC**：L3 作出授权决策并发起 Grant 同步或吊销；L2 受管环境域的节点 RPC 处理器负责相应跨节点调用。

已完成准备的请求固定到当时的 Daemon 实例。先查该实例的 `READY` 连接，跨节点时再查持有节点的有效内部地址。即使环境号和 Server 节点都没变，也不能改发给新进程。对照[宿主路由](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/preparation/EnvironmentHostRoutes.java)和[节点租约与实例匹配测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/environment/preparation/EnvironmentHostRoutesNodeLeaseIntegrationTest.java)，分别检查实例、连接租约与远端节点租约。

### 宿主语言服务

语言服务器协议（LSP）查询不走上述节点转发。Server 协商 `lsp` 能力，不下发语言服务器配置。Builtin 和 Local 的活跃执行通过 `kk-cli lsp` 调用本机 Daemon：

1. 先用 `kk-cli lsp list` 查看服务状态，再核对宿主运行时依赖。[服务管理](../../../environment/cmd/kk-cli/execution_tools.go)对卸载另查环境所有者身份，服务仍在使用时也可拒绝卸载。
2. 定义查询、工作区符号搜索或 Java 反编译找不到文件时，检查调用方的工作目录（`cwd`）。[CLI 路径解析](../../../environment/cmd/kk-cli/lsp_query.go)在调用端转为绝对路径，不以 Daemon 的启动目录为基准；反编译的 `jdt://` 目标不转为本地路径。

## 主机软件与平台技能

Environment 根据本机软件和随包实现提供 Runtime。平台的类型目录只限定可以适配哪些程序；Server 不建 Runtime 表，不把探测结果当作持续有效的执行资格。访问以下接口需要当前环境的有效所有者身份，直接共享的执行权不包含管理权。路径相对 `/api/platform/environments/{environmentId}`。

| 请求 | 内容 |
| --- | --- |
| `GET /events` | 返回最近至多 200 条连接事件，没有连接记录时返回空列表。 |
| `GET /runtime` | 连接尚在准备时也可请求运行快照；本次连接还没有快照时返回不可用，不沿用上次结果。 |
| `GET /local-runtimes` | 查询安装状态、版本、支持状态与原生角色能力，不安装或升级软件。 |
| `POST /local-runtimes/{runtime}/inventory` | 指定绝对 `cwd` 和 `kind`（`models`、`skills`、`commands`、`tools` 或 `mcpServers`）。显式发起，可能加载原生插件。结果区分 `ok`、`unsupported`、`unavailable`，`partial` 标识不完整；最多 256 项，不下发原生配置或凭据。 |
| `GET /installed-skills` | 只读查看当前安装清单，每项含 `id`、`name` 和 `sha256`。 |
| `POST /sync-skills` | 无请求体。安装或更新已选包，删除其余安装项，返回实际清单。 |

环境所有者管理技能包副本。更新包或更改绑定后，提交后的后台任务尝试刷新 `READY` 环境；上线和手动同步也按当前环境选择重新计算安装清单。共享 Agent 不影响清单。精确范围和同步失败处理见[技能库与同步](l3-harness-platform-spec.md#技能库与同步)。

## 一次性绑定码、安装卸载脚本与在线升级

1. 所有者调用 `POST /api/platform/environments/{id}/bind-codes`，正文提交 `expectedVersion`。签发不增加卡片版本，新码替换旧码，按数据库时间有效 30 分钟。数据库只存 SHA-256 摘要。
2. 安装器通过标准输入把绑定码交给 `kk-cli daemon bind`。`POST /api/daemon/bind` 不使用浏览器登录态，请求体最多 4096 字节，JSON 只含字符串 `environmentId` 和 `bindCode`。
3. Server 先锁定启用的所有者账号，再锁卡片并检查有效期。输入无效、卡片不可用、账号停用、绑定码错误或过期均返回 401。成功时原子清码、替换注册令牌摘要并将版本加一，返回部署 UUID `deploymentId`、环境号、名称、Daemon 注册令牌和 Server 公钥。签发与兑换响应均禁止缓存。绑定时 CLI 核对响应中的部署与环境是否匹配选择器；Daemon 注册确认也核对部署 UUID，不能因为另一部署的环境号相同就接入。

- **免登录脚本端点**：脚本不读取卡片记录，不提供登录态或管理权限；绑定仍须有效绑定码。脚本使用完整选择器 `<deploymentId>.<environmentId>`，对应 `~/.kk-studio/environments/<selector>/` 下的卡片目录。宿主机运维命令若用短环境号或名称遇到歧义，改用完整选择器。
  - 安装脚本（`GET /api/platform/environments/{id}/install-script?os=`）：仅在 HTTPS 或回环 HTTP 下生成下载官方安装器的命令（绑定码通过 `KK_STUDIO_BIND_CODE` 环境变量传递，不进入 URL 或脚本正文）；非回环 HTTP 返回含错误退出提示的拒装脚本（`200 OK`）。
  - 卸载脚本（`GET /api/platform/environments/{id}/uninstall-script?os=&deleteCardData=`）：在外层操作锁 `~/.kk-studio/environments/install.lock` 保护下，默认移除服务、程序和本卡片的技能目录，保留配置、凭据与用户数据。仅 `deleteCardData=true` 同时删除本机卡片目录；缺少受管程序时拒绝清除数据。

### 受管在线升级

所有者调用 `POST /api/platform/environments/{id}/update-daemon`，不能指定版本或下载地址。Server 根据宿主平台选择与自身版本一致的官方 GitHub Release，确认归档、校验文件、平台元数据与许可证文件齐全。

- 探测发布前记录当前 `READY` 租约，探测后按该租约重读运行快照。已是目标版本返回 `CURRENT`，同一目标正在更新返回 `IN_PROGRESS`，均不重复下发。
- 准入与发送分别查询租约，再在本机会话锁内复核就绪状态。准入只对同一会话和操作号有效；连接换代不会把旧命令转交新连接。数据库租约检查与本机入队不是同一个事务。
- 没有可用发布、其他版本正在更新、有在途调用或仍有 Work 依赖该环境时拒绝启动。
- `SENT_UNCONFIRMED` 只表示已发出命令，不代表升级成功。Server 不创建任务行，后续通过运行快照查看进度。安装器校验归档的 SHA-256，就绪最多等 **120 秒**，再核对同一进程和代次稳定在线 **60 秒**。程序就地更新到卡片固定目录，`.work` 只用于暂存与恢复，不保留按版本排列的程序目录。验证失败会尝试恢复，运行快照和 `last-operation.json` 用于区分恢复结果。

## 受管 IDE 的连接边界

受管 IDE 需要当前 `READY` 的 Daemon、匹配的 `ide` 能力和受管版本，以及独立的 IDE Origin。打开视图时核对环境使用权（包括对本人的有效直接共享），建立与本次 Studio 登录会话及视图绑定关联的授权；这不授予卡片配置或升级权。IDE 静态资源由 Server 在 IDE Origin 提供，页面及宿主动态接口转发给持有连接的 Daemon，编辑器数据走单独的数据通道。

打开视图收到 `409 IDE_ORIGIN_UNAVAILABLE` 时，先核对 `kk-studio.ide.origin` 与浏览器实际访问的 Studio 地址。HTTPS 要求同站点、不同主机名的 HTTPS Origin；本地或局域网 HTTP 要求同主机、不同端口。默认本地部署用 `127.0.0.1`，不要混用 `localhost` 和该 IP。

## `platform-daemon-server` 协议核心边界

`platform-daemon-server` 不依赖 Spring 或产品模块，专注无框架的线协议与连接会话状态机：

| 包 | 职责 |
| --- | --- |
| `platform.daemon` | 值对象、能力快照、运行态、升级命令与路径语法校验 |
| `platform.daemon.protocol` | [`control.proto`](../../../server/platform/daemon-server/src/main/protocol/control.proto) 等 [Protobuf 协议](../../../server/platform/daemon-server/src/main/protocol/)、4 字节成帧与严格校验，控制协议版本为 2 |
| `platform.daemon.server` | 会话准入、租约核验、Grant 控制协议状态管理、在途调用追踪与退出回执确认 |
| `platform.daemon.transport` / `ide` / `relay` / `localturn` | Noise IK + Mux 上的控制/能力/中继/Local 回合流传输与受控 IDE HTTP 转发边界 |

## 参考文档

- [Harness Environment](../harness/environment.md)：Environment 原子能力目录、JSON Schema 唯一源与协议硬限额
- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
