# Environment Daemon

Environment Daemon 是部署在目标宿主上的 Go 独立进程，负责把 Platform 的能力调用安全地执行在该主机的文件系统、进程与工具链中，并托管 code-server IDE。控制连接只承载协议与数据；连接中断后，进程内已接受的任务仍由同一 Daemon 管理。每个 Environment 使用自己的配置、注册凭据、运行数据与 Daemon 实例。安装与运行入口见 [Environment Daemon 安装与运行](../operations/environment-daemon.md)；模型工具契约见 [内置工具](builtin-tools.md)。

Daemon 源码位于 [`daemon/`](../../daemon/)，由 Go 1.27.4 构建为唯一可执行文件 `kk-cli`；扩展宿主桥接使用 JavaScript，随 IDE 扩展目录一起分发。发行归档复用受管 code-server 的 Node 24 运行 IDE 与 LocalAgent bridge，归档中的 ripgrep 支持工作区搜索、快速打开。目标主机无需安装 Go、JDK、Node 或 ripgrep；Bash 与配置中的语言服务器由宿主提供。

## 启动与本地状态

唯一入口为 [`cmd/kk-cli`](../../daemon/cmd/kk-cli/main.go)。它负责卡片绑定、Daemon 启动及宿主侧短命令；具体卡片布局、选择规则与运行方式见下文。

## kk-cli 卡片与执行期入口

Studio 生成的一条安装命令调用官方安装器，安装器用暂存的 `kk-cli daemon bind --studio <origin> --env <uuid>` 绑定卡片，再发布程序和启动服务。该子命令从非终端 stdin 读取一行绑定码；终端输入时禁用回显。绑定码经验证 Studio 身份的 HTTPS 或受信回环 HTTP 放入 `POST /api/daemon/bind` 请求体，不跟随重定向。指定的 origin 写入本地卡片，并作为 Daemon 唯一连接 origin，不从 `daemonConfig` 读取。卡片存于默认根 `~/.kk-studio/environments/<environmentId>/`。卡片 `daemon.json` 保存 `studioOrigin`、`environmentId`、`environmentName` 和 base64 编码的 32 字节 X25519 公钥 `studioPublicKey`，`daemon.token` 单独保存凭据。POSIX 卡片目录为 `0700`、两文件为 `0600`；Windows 使用受保护的当前用户专用 ACL。替代卡片根由 `--card-root <absolute-dir>` 指定，根目录及其父目录都必须对当前用户私有。

Studio 是代理、Bash、LSP 与 LocalAgent 并发配置的唯一来源；这些设置不是 Daemon 命令行或环境变量的手动选项。控制连接通过空的 `SETTINGS` 握手绑定 Environment，随后由 `ENVIRONMENT_CONFIG` 交付配置快照。Daemon 在卡片目录按 issuer 派生的 `configuration-<issuer hash>.json` 私有缓存已接受的配置快照：内容是规范化的协议 `DaemonConfiguration`，不含 `mcp_servers`，因此 MCP 设置与凭据不落入此缓存。issuer hash 由 Studio origin 与公钥确定；重新绑定到不同 issuer 时不读取旧 issuer 的快照。Daemon 重启时先用缓存代理连接，再校验同版本快照并从认证连接取得 MCP 设置。`kk-cli daemon check <name|uuid>` 只读验证卡片元数据、凭据与当前 issuer 的配置缓存，缓存加载与 `daemon start` 相同。预检不启动服务、不创建锁文件、不恢复未完成的重新绑定；可在 Daemon 运行期间执行。

`daemon bind` 拒绝正在运行的卡片；安装器重装已有卡片时会先停止受管服务，确认运行锁释放后再调用绑定。兑换成功使旧注册凭据失效，CLI 原子替换本地绑定元数据与 token。`kk-cli daemon start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]` 按 UUID 或精确名称选择卡片，重名时使用 UUID；选项都跟在 selector 后。启动取得 `daemon.lock` 后装配并常驻运行。状态与配置默认目录按卡片隔离；OS 服务调用同一 `kk-cli daemon start` 命令。

发行资源与 `kk-cli` 位于同一个运行时发行目录；code-server 位于 `runtime/code-server/`，IDE 扩展位于 `ide-extension/`，LocalAgent bridge 和 Node 许可证位于 `runtime/localagent/`。安装器以卡片 UUID 管理发行版与 OS 服务。宿主手动调用 CLI 时，使用 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。LSP 安装 helper 与 `ide-recovery list|export|archive` 保持 `kk-cli` 顶层 helper 命名空间，IDE 草稿导出与离线归档仅支持 Linux/macOS，见[本地 IDE 草稿恢复](../operations/environment-daemon.md#本地-ide-草稿恢复)。

执行期命令包括 `space inspect`、`session history|export`、`env list|cp|exec`、`mcp list|call` 和
`plugin list|call`。Local Agent 与 Builtin `shell` 共用该命令面。常规执行期命令通过 `POST /v1/call` 向 `KK_IPC_ADDR` 指定的本机回环地址发送 `{operation, args}`，
以 `KK_EXECUTION_HANDLE` 作为 bearer。Daemon 在本机校验句柄和允许的操作；`mcp` 在本机执行，`plugin` 等转发操作经当前 READY `control` 流发送执行 ID、回合 ID、冻结的会话 cwd、操作和参数，不转发 bearer。每次请求单独关联结果，断线不重放。`env list` 输出 `{"environments":[...]}`，条目包含 ID、名称、所有者 ID 和在线状态；未注册的操作返回暂不可用。失败时 CLI 输出简短诊断并以非零码退出。

Builtin `shell` 的 `process.exec` 调用携带 Studio 提供的执行身份时，[`executionipc`](../../daemon/internal/executionipc/)
在内存中签发绑定该调用的随机 256 位句柄。Builtin 从执行身份取冻结的会话 cwd，Local 从冻结的回合计划取 cwd；Daemon 校验它是本机绝对路径并随句柄固定，不使用 shell 或原生进程的当前目录推断。Daemon 把回环地址和句柄注入子进程，在 Bash 登录初始化后将 `kk-cli` 所在目录置于 `PATH` 首位。
调用返回、取消或超时即失效，并取消在途的 IPC 等待；Studio 对每次转发操作独立复核执行状态和当前权限。
IPC 不隔离同一操作系统账号下的进程，句柄不随 Daemon 重启恢复。

### 宿主 MCP 与 Studio 插件工具

Environment 所有者通过 `daemon_config.mcpServers` 配置 stdio（`command`、`args`）或 Streamable HTTP（`url`）服务。stdio 从 Daemon 的运行环境启动，配置的 `env` 会覆盖同名变量；HTTP 请求使用配置的 `headers`，不跟随重定向。`env` 和 `headers` 只通过写入专用密钥更新设置，Studio 只在认证加密的 `control` 流下发；普通读取、导出、诊断和 Daemon 的私有配置缓存都不包含密钥。远程 HTTP 服务应使用 HTTPS。

Daemon 用官方 MCP Go SDK 按配置代次复用连接，不经过 Studio 调用 MCP；配置换代后，仅已接纳请求继续使用旧连接。READY 控制连接提供持续的 Studio 授权依据；失联后最多保留 15 秒复核窗口。窗口到期时拒绝新的 MCP 请求并取消在途调用；重新达到 READY 后可接纳新请求，不重放旧调用。调用因授权到期在发送前被拒时，CLI 报告工具未执行；调用已发出但连接中断、无法确认结果时，CLI 报告结果未知。每次本地 MCP 请求至多两分钟，句柄撤销或 Daemon 停止可提前取消等待，旧代在请求结算后关闭。`plugin` 在 Studio 按执行 Actor 租用插件，详见[插件工具](plugins.md#执行期插件工具)。

- `kk-cli mcp list [<server>]` 和 `kk-cli plugin list [<plugin>]` 输出 TypeScript 风格签名与说明；超过两个可选参数时折叠，`--all-parameters` 展开。
- `kk-cli mcp call <server>.<tool>` 和 `kk-cli plugin call <plugin>.<tool>` 接受 `key=value`、`--key value`，或单独使用 `--args '<json-object>'` / `--args -`。按 Schema 处理命令行标量，字符串参数保留原文；显式 JSON 保留其类型。字符串与枚举参数的 `@path` 读取本地 UTF-8 文本作为参数值；其他声明为文件的参数通过 Studio 授权的签名 PUT 流式上传文件原件，不把文件内容放入命令行参数。
- 文件参数上传完成并校验 S1 完整状态、大小与 SHA-256 后，调用参数使用操作范围内的 `resource://files/<id>` 引用；数组文件参数使用单项列表。文件传输调用结果未知时，Studio 将输入上传与暂存产出一同保留 5 分钟，到期清理；Studio 节点丢失后由 Storage 的上传到期机制回收。状态查询只读取原操作在 Studio 节点上的短期回执，不重放调用。
- 授权的 staged/session 资源在对应操作范围内保留；Daemon 通过签名 GET 获取资源并校验，再原子发布到受管 Temp。对象存储字节通过直接 HTTP 访问传输，并按已验证元数据校验；输出不包含签名 URL。短文本直接输出；内联图片、音频、二进制、超过 64 KiB 的文本和插件下载物写入冻结会话的 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`，并输出文件的绝对路径。失败信息是 `{target, tool, issue}` JSON。未能确认调用结果时，不自动重放。

## 控制会话与运行时

主要实现位于 [`internal/runtime`](../../daemon/internal/runtime/) 和 [`internal/transport`](../../daemon/internal/transport/)；控制协议的唯一 Schema 是 [`control.proto`](../../platform/daemon-server/src/main/protocol/control.proto)，Go 生成代码在 [`internal/protocol`](../../daemon/internal/protocol/)。服务端先绑定 Environment 并发送 SETTINGS，再发送完整 ENVIRONMENT_CONFIG 快照；配置可用后 Daemon 进入 READY。配置校验失败时 Daemon 上报状态并等待修复，不会把无效配置作为已应用配置公布。

控制流的单次接收超时只结束本次等待；正在读取的帧由下一次接收继续取得，不重置控制流或并行的 IDE 流。Daemon 定期发送心跳；连接中断后按退避策略重连。能力调用通过 invocation journal 去重，并在重连后响应 RECOVER，使已受理任务可以恢复对账而不重复执行副作用。取消、超时和关停都由运行时协调执行器收敛；子进程只有在受管范围结束得到确认后才报告退出。运行状态通过 READY、HEARTBEAT 和 RUNTIME_STATUS 上报。

注册准入的永久凭据拒绝以 `GOAWAY(UNAUTHORIZED)` 表示，Daemon 无论此前是否已成功注册，都以不可重试错误 `ErrRegistrationRejected` 结束运行；`kk-cli daemon start` 将原因与处置写入 stderr，并以状态 `0` 停止以免服务管理器重启；尚未绑定、注册摘要为空或 token 不匹配的卡片属于此类。临时无法取得路由（包括路由仍被占用或 Environment 所有者已停用）以 `GOAWAY(UNAVAILABLE)`（Mux code 11）表示，注册连接没有获得新绑定，Daemon 保留卡片凭据并按现有有界退避重连。

Studio 停用 Environment 所有者时，事务内围栏该 owner 现有路由：旧 lease token 轮换、旧租约立即失效，注册 token 与 route generation 保留。提交后各 Studio 节点关闭属于旧 lease 的 pending 握手或打开连接；迟到通知不能关闭重新启用后建立的新代次。重新启用后 Daemon 可用原绑定与 token 重连，成功握手后恢复 READY。连接关闭和撤权只表示授权/路由失效，不是对远端执行或受管进程退出的确认；执行退出仍只按独立退出证据对账。

### 点对点中转

READY 后，Daemon 接受 Studio 打开的 `relay`，先验证本次注册的实例、路由代次和公钥，再在流内响应端到端 Noise IK。首个加密 `AUTH` 必须提交 32 字节秘密，并与 Studio 给出的引用及握手对端公钥匹配；过期或已消费的许可会被拒绝。内层 `file` 流以优先级 2 打开。可信的上传 cwd、操作键与读取条目 ID 只从 Studio 外层连接接收；内层不能指定宿主路径或自行扩大操作范围。`ControlConnection.OpenRelay` 使用已签发的票据发起同样的内层连接。

`file` 的 UTF-8 JSON OPEN 不超过 2 KiB。`upload` 传 `operationId`、`name`、`size`、`sha256` 和 `mediaType`；ACK `SEND` 后写原始字节并 FIN。`status` 只传 `operationId`；查询已发布操作或重放匹配的上传时收到 `RESULT` ACK，直接 FIN，不再传文件。Daemon 以优先级 0 的 `control` 发送 `TEMP_PUBLICATION`（oneof 50，含请求 ID、票据引用、操作 ID 和实际发布事实）；只在 `TEMP_PUBLICATION_RESULT`（51）带回执 ID 后，才在 `file` 的 DATA 返回 `{status:"COMPLETE",receiptId}` 并 FIN。若中断或报告未成功，可用同一操作重新签票查询，宿主不重复发布。

`read` 不接受额外 OPEN 参数，`READ` ACK 提供实际发布的大小与摘要，DATA 直接承载受租约保护的文件字节。缺失或清理过的条目返回 `REMOVED`，超过期限的条目返回 `EXPIRED`；有租约的读取不因 Temp 清理中断。上传与读取共享命令输出所用的单一 Temp Manager 和配额。

#### 跨环境文件复制

`kk-cli env cp --from <Environment UUID> --to <Environment UUID> <绝对源路径> <绝对目标路径>` 复制普通文件。Studio 复核两端资格；发起 Daemon 在本地处理同宿主的一端，其他端使用 Noise AUTH 下的 `file` 票据。票据只允许指定操作的读取或上传；路径由 Studio 授权，不从内层 OPEN 自报。

目标使用同目录 `.part` 暂存，校验实际大小和 SHA-256 后原子发布；目标已存在则不覆盖，源始终保留。本地与远端发布共用目标实例的有界回执表，按操作身份只受理一次，在回应前记录结果。只有 `COMPLETE` 表示发布成功。本地发布在原子发布前向 Studio 取得最后准入：Studio 在短事务内锁定两端使用资格，再复核原执行、待发布操作与目标实例；发给发布端的判定先提交，文件发布不在数据库事务内。COPY 发布端对已经认证并送达 handler 的 upload OPEN，在可确定未进入发布流程时可原子封存 `CopyOutcome.NOT_STARTED = 8`；Studio 通过既有 `ENV_OPERATION_RECEIPT_QUERY` 读取该结果，同一操作绝不因此重试发布。可查询时 CLI 沿用原 `operationId` 对账，不重传；若目标实例/路由不可达则结果仍不确定，并非保证能取得确认。

#### `exec` 流契约

`kk-cli env exec --env <Environment UUID> --workdir <绝对目录> -- <cmd...>` 通过本机 `POST /v1/exec` 校验执行句柄。源 Daemon 向 Studio 申请仅允许 `exec` 的票据，再经认证的点对点连接执行；CLI 分别输出 stdout/stderr；本机 IPC 的结束帧携带操作 ID、结果状态和可选的实际退出码。取得实际退出码时 CLI 使用该退出码；已终止但无退出码时报告已终止并以 CLI 错误退出。未启动与结果未知各有独立诊断，并显示原 `operationId`；CLI 不自动重跑命令。CLI 不读取 stdin；`exec` 线协议及本机 IPC 支持有限的可选 stdin 字节。

[`exec` 流编解码器](../../daemon/internal/transport/exec_wire.go)与[受管进程实现](../../daemon/internal/transport/exec_target.go)使用同一线协议。定义在 [`control.proto`](../../platform/daemon-server/src/main/protocol/control.proto)，不占用控制流的 `Envelope` 编号。Go 和 Java 使用[同一组 wire 样例](../../platform/daemon-server/src/main/protocol/golden/exec/wire.hex)。

- 内层流类型为 `exec`、优先级为 2。OPEN 是至多 8 KiB 的 `ExecOpen`，包含 `operationId` 和 `start`。`start` 携带绝对工作目录、原样 argv、可选的有限字节 stdin；目标不拼接 shell 命令或传递执行句柄。ACK 无负载，只表示接受流，不证明进程已经启动。
- 目标按 Studio 票据核对执行 ID、回合 ID、操作 ID、工作目录与固定准入截止时间。Studio 发证固定 `startBefore = issuedAt + 25s`；部署要求 Studio 与目标 Daemon 时钟同步且绝对偏差不超过 10s。目标准入采用半开窗口 `[startBefore−25s−10s, startBefore+10s)`，下界接受、上界拒绝；ACK 使用同一有效上界，调用 supervisor 前重新校验逻辑 start 准入，ACK/调度延迟不重新开放窗口。只有 scoped EXEC/COPY relay 的目标 AUTH 与 replay-cache 将过期上界延至 `expiresAt+10s`；Studio 票据与 RTC 信令的校验、普通 FILE/Temp 的授权保持原截止。COPY carrier 另可持续至 `expiresAt+10s+30min`。内层 OPEN 本身不携带执行授权。时钟超出预算时可能拒绝或无法确定对账。
- Studio 登记操作时冻结发起身份和端点资格；EXEC 目标与 COPY 来源/目标都是授权依赖，撤销端点资格只收回精确命中的 REMOTE 操作授权，不因此停止仍有资格的发起回合。端点资格由冻结 Actor 与不可变资产 owner 推导（相等为 OWNED，否则 SHARED）；共享空间取冻结授权来源中的空间。签发、开流和活动 relay 复核原操作，重新共享不恢复旧票据。撤权关闭承载后，目标按现有租约收敛受管范围，Studio 仍须从证据宿主独立取证；撤权不是退出回执。
- DATA 的每条消息是四字节无符号大端长度（不含长度字段）加 `ExecPacket`，正文至多 8224 字节。启动流中源每 2 秒发 `renew`；目标可分别发送至多 8 KiB 的 stdout / stderr，再发一个 `outcome` 和 FIN。租约为 5 秒，硬截止为 5 分钟，失联、FIN 或逾期后不再续租。目标尝试终止受管范围；无法证明退出时不编造退出码。
- 回执按执行 ID、回合 ID 和 `operationId` 存在当前 Daemon 实例的有界账本，不包含输出。EXEC `NOT_STARTED` 确认该许可未进入进程启动边界；`EXITED` 确认已观察到退出，`TERMINATED` 确认受管范围已收敛（包括启动边界内失败、但已证明没有存活进程）。只有实际取得退出码时才提供退出码；`NOT_STARTED` 不带退出码，null 退出码绝不能解释为退出状态。`RUNNING` 与 `UNKNOWN` 不确认退出。

点对点端点优先使用 WebRTC DataChannel。端点分属不同 Studio 节点时，SDP 沿受理该票据的签名单跳 WebSocket 转发到 Daemon 所在节点，无须另建信令连接。本机承载适配器位于 [`internal/transport/webrtc.go`](../../daemon/internal/transport/webrtc.go)，使用纯 Go 的 Pion 传输可靠有序的二进制记录。Studio 先按同一张票据受理外层 `relay`，在建连时读取 `mux.stunUrls`，并在已认证 `control` 流上交换含 ICE 候选的 SDP；空列表不配置公网 STUN。直连未建立时使用已受理的 `relay` 承载，不重新签发票据。选定承载后才开始内层 Noise Mux，`AUTH` 只提交一次。直连期间空闲的外层流保留授权复核；外层撤权或断开即关闭内层，已经受理的业务流按原操作 ID 对账，不自动重放。仅当外层 OPEN 明确返回 `REFUSED_STREAM` 和 `TARGET_RELOCATED`，证明旧目标尚未受理时，Daemon 在原准入期限内重签一次并重开该载体；重签沿用原 `startBefore` 与 `expiresAt`，已受理操作不重放。过期但已鉴权的 OPEN 只在有效截止后的 30 秒半开区间内可建立未启动回执；超出区间且没有回执时为 UNKNOWN。

停止或撤权后，发起端停止续租和传输，不再代替 Studio 查询目标或报告退出。Studio 通过证据宿主原 Daemon 实例的 READY `control` 连接交换 `ENV_OPERATION_RECEIPT_QUERY` / `ENV_OPERATION_RECEIPT_RESULT`，独立对账已登记的 `env exec` 或 `env cp`；EXEC 探测预算为 652 秒、COPY 为 2150 秒，都是有界查询窗口，不保证所有操作都能确认。Environment 归档会关闭路由且不允许重新注册；若证据宿主不可达或实例更换，不能制造回执，退出保持待确认或由用户显式放弃等待。普通拒绝、断线、查询 miss 或未确认状态都不代表命令退出。

### 能力装配与运行时调度

`internal/runtime` 负责会话、能力调用、取消与终态对账；Transport 提供连接和资源端口，coding、LSP 与 IDE 实现各自的能力。配置更新只有在候选配置验证及资源准备成功后才发布为有效快照，旧资源代际继续服务已经接受的调用，直至调用结束。

Studio 是可编辑 Environment 配置的权威。候选快照按版本串行校验和应用；有效候选更新运行快照，失败时保留已生效配置并报告对应错误。卡片文件只保存绑定身份、Studio 公钥与注册凭据；代理或 LSP 配置变化不会改变已受理调用正在使用的资源代际。

## 能力与宿主资源

Go 能力实现位于 [`internal/coding`](../../daemon/internal/coding/) 与 [`internal/lsp`](../../daemon/internal/lsp/)。文件读写与编辑、查找与检索、命令执行及 LSP 查询均在 Daemon 侧执行。检索由 Go 实现，不依赖外部 ripgrep。文件写入与编辑在提交前先计算完整 review；review 超出传输预算时整次调用在写入前被拒绝，不会留下已改文件却无法送达审批内容的状态。命令执行在进入原生监管器或输出存储之前失败时报告未执行事实，已进入执行后的失败才声明副作用可能发生。能力 Schema 的源是 harness 的 Java classpath 资源，`internal/capability/schemas` 是生成副本；同步脚本比较去掉尾部空白后的文本，Java 一致性测试再按字节校验。完整模型可见说明见 [内置工具](builtin-tools.md)。

### Agent 上下文

`agent.context` 按调用传入的绝对 `cwd` 读取宿主上下文，不执行技能或安装器。技能来自
`~/.agents/skills/*/SKILL.md` 和 `<cwd>/.agents/skills/*/SKILL.md`，使用单一 YAML front matter 文档中的
`name` 与 `description`；同名时项目技能优先。每个技能根最多扫描 512 项、读取 128 个技能，每个技能文件最多
64 KiB。技能根内只允许不越界的相对符号链接。无效或无法读取的单个技能条目记入 Daemon 诊断日志，不返回该技能，也不影响其他技能和规则。Daemon 每次调用重新检查文件和目录，只按文件内容缓存解析后的技能元数据；
修改、替换或删除源文件在下次调用生效。

规则按全局、项目顺序返回，连同各自的绝对来源路径：全局默认 `~/.agents/AGENTS.md`，可由调用传入的
`builtinAgentsMdPath` 覆盖；项目为 `<cwd>/AGENTS.md`。每个规则文件最多 32 KiB。不存在的默认文件无需创建；
显式配置的文件必须存在。规则文件读取失败、无效或超限时返回错误，不返回部分上下文。请求和结果字段见
[原子能力目录](harness-environment.md#原子能力目录)。

### 命令执行环境

命令使用配置的 Bash 以非交互登录 shell 执行；Daemon 只用自身 PATH 解析该 Bash，并在启动与每次应用配置时
运行登录 shell 采样一次登录环境。LSP 可执行文件发现、`read` header 的 `lsp:` 支持判定与语言服务器启动都用
这份登录环境，查找不回退到 Daemon 环境；语言服务器子进程的环境是 Daemon 进程环境叠加采样变量。启动时采样
失败只记录本地日志并照常启动，LSP 在下次成功应用配置前不可用；应用配置时采样失败上报为该次配置应用失败。
修改登录配置后，下一次命令会重新加载它；重新保存卡片或重启 Daemon 可刷新 LSP 使用的快照。

### 原生进程监管

子进程由 [`internal/native`](../../daemon/internal/native/) 的平台监管器管理。POSIX 使用独立 session 与受控 helper 收敛进程范围；Windows 使用 Job Object。工作目录不是文件系统沙箱：进程以 Daemon 运行用户的操作系统权限访问文件。宿主必须提供 Bash 及需要的语言服务器。

命令与检索的较大输出写入宿主 [Temp](../../daemon/internal/temp/)，结果保留有界预览和 `details.textOutput.path`，可用 `read` 分页或 `grep` 检索。文件位于 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`，带执行授权的 shell 使用冻结的会话 cwd，直接调用 `process.exec` 时使用其工作目录，检索使用搜索目录（单个文件则使用其所在目录）。首次创建 `.kk-studio/temp` 时独占创建内容为 `*` 的 `.gitignore`，不改已有文件；工作目录不可写时无法保存完整输出，结果仍提供预览。

Temp 只在 Environment 卡片数据目录的 `temp-manifest-v2/` 保存清单；文件内容保存在各自工作区的受管条目目录。清单使 Daemon 重启后仍能查询发布回执并继续清理。每张 Environment 跨工作目录合计 2 GiB，包含在途预留和 `.part` 中的字节。写入先预留，再校验实际大小和 SHA-256，以不覆盖的方式原子发布；回执记录条目 ID、相对路径、大小、摘要与发布和到期时刻。条目发布 72 小时后不再接受新读取租约。Daemon 启动时及每 30 分钟独立清理，不扫描工作目录；配额不足时，先清理过期条目，再按发布时间从早到晚回收。活跃写入、读取租约和执行持有不会被回收；没有可回收空间则拒绝写入。Local 使用冻结逻辑 cwd 解析规范真实 workspace，并据此校验 Temp manifest、附件与 handoff；原生 runtime 的 cwd 始终保持冻结逻辑值。

受管上传在同一 Temp 清单中按授权方提供的操作键对账。操作键绑定上传者和放置，不是浏览器声明的文件 ID。失败关闭写入即释放预留；已确认发布后，重放只能取得同一条目的结果。清理文件后保留操作墓碑，以便延迟重试和回执对账；这 7 天内阻止旧操作再次发布，到期后由下一次清理移除墓碑。墓碑不占文件配额。读取端按受管条目 ID 从清单打开文件并持有租约，不接受调用者指定路径。

二进制资源通过 [`internal/transport`](../../daemon/internal/transport/) 申请服务端票据并直接传输，不经控制消息承载字节。更新由 [`internal/update`](../../daemon/internal/update/) 负责。受管在线更新会临时暂停监管：先停止受管原生进程并拒绝新启动。若停止受管进程失败、安装器未能准备就绪，或安装器报告失败且 Daemon 仍在运行，则恢复监管；成功交接后保持暂停。监管器关闭（`Close`）后不可恢复。

### LocalAgent

[`LocalRuntimeHost`](../../daemon/internal/localagent/) 为每个回合启动一个单独监管的 Node 24 [bridge](../../daemon/localagent-bridge/README.md)。bridge 通过 OAR 按原生会话 ID 恢复历史；只有在首次投递 prompt 前恢复失败且已准备好 handoff 时，才可改开新会话。Daemon 为受管回合签发临时 IPC 句柄。逻辑终态使句柄失效；只有原生监管层能独立确认进程范围退出。中断被接受、Daemon 失联和重启都不构成退出证明。

Studio 在当前 READY owner 节点使用 `EnvironmentLocalTurnClients`。`control` 上传冻结计划与原始启动授权，用同一执行身份对账，重连不更新原授权。Daemon 先持久接受再启动进程；同一已接受计划只返回状态。Studio 在原路由记录 START offer 后不会重发：即使随后的 ATTACH 空查也不是未启动证据，Worker 通过 `ATTACH(seal_if_unstarted)` 请求 Daemon 持久封存迟到 START 后取得证明。结果以 `no_start_evidence` 明确区分 `DEFINITIVE_REJECTION`（原路由明确拒绝，包括直接启动缺少必需 handoff 的 `HANDOFF_UNAVAILABLE`）、`SEALED`（持久禁止该授权之后启动）和 `PRE_PROCESS_FAILURE`（已接受但宿主确知未创建进程范围）。缺少必需 handoff 在调用宿主前明确拒绝；原生恢复的 fresh fallback 只有在 prompt 尚未投递且 fallback 已准备有效时才可选用。普通空查仅能在原实例/路由、授权启动窗口内用于首次 START；换路由空查、过期记录或不确定结果都不证明未启动。ATTACH 对账先于订阅；记录不确定或无法确认时不重发原输入。

Studio 打开 `agent-turn` 流时传回合、执行、epoch 和已提交 cursor。连接断开不停止原进程；同源、连续的正文才可补发。客户端读到事件不产生 ACK；调用方提交 Entry 与 cursor 后显式确认。Daemon 收到 ACK 才推进确认游标。逻辑终态和带确认标志的退出回执是独立事件；正文缺口时状态回执仍可对账，缺口本身不能作为游标或退出证据。

卡片数据目录的 `local-turns/<turnId>.json` 是 owner-only、逐回合原子写入的 journal。最多保留 128 条记录，未 ACK 事件正文预算 1 MiB，单记录硬上限 4 MiB；Daemon 会先等待读取方 ACK 释放空间，超过有限等待仍无进展时才裁剪旧正文并显式报告缺口。终态与退出事实独立于可回放正文保存。非活跃记录保留 24 小时；悬而未决的旧记录过期不代表退出。journal 严格解码与校验，不迁移旧格式；损坏、读取或持久化失败是启动错误，不重发 prompt，也不伪造退出。并发上限默认 4，可由控制配置快照 `localAgent.maxConcurrentSessions` 指定（1–128）。

Local 计划中的 Temp entry ID/文件名由 Daemon 对照本机 Temp manifest 与规范 workspace 验证，生成宿主绝对路径供原生输入使用；无效或不可用的普通附件列为 unavailable。恢复只按 journal 保存的 manifest 身份（entry ID、文件名、规范 workspace）核对清单，不读取文件或解析 cwd；manifest 条目缺失或身份不符时发出警告并逐项 prune。文件已删除或工作区已移动但条目仍在 manifest 中，不阻止恢复，该 pin 仍可能计数并受持有保护，直到确认退出或记录到期。bridge 在进入 journal 前将工具输出投影为至多 4 KiB 文本（图片以 `[image omitted]` 占位并计数，其他块只计数），不存图片 base64。Studio 的 Local 投影最多记录 512 次工具调用元数据，输入预览限 1 KiB，工具输出文本预览总预算 256 KiB；超限只缩减/省略工具细节，不裁剪助手文本或文本推理，也不因该投影限额制造 `HISTORY_GAP`。

START 实际取得的 Temp pin，以及已接受或结果未知的 STEER 请求实际取得的 pin，持有到受管范围确认退出，而不是到逻辑终态、Abort 或连接断开。START 持有与接受证据同次持久化；STEER 则在派发前将持有与待对账回执同次持久化。确定拒绝或未投递时清除对应请求的持有，结果未知则保留必要持有。Daemon 对 STEER、ANSWER、ABORT 统一分类：`accepted`、`answered`、`declined` 为已接受；`rejected`、`unsupported` 为确定未接受并清除题目占用及该请求持有；`unknown`、缺失或未知 kind 均为 `DELIVERY_UNKNOWN`，保留题目占用及已取得的持有，并拒绝同题新 request ID。确认退出或记录清理后释放；普通 Temp 到期和配额清理不会回收被执行持有的条目。

macOS 的原生 helper 每 200 ms 通过 sysctl 对受管根采样，以 PID 与启动时间登记已观察的后代，包括改变 session 或进程组的进程。回收需确认原 session（含其进程组）和所有已登记后代均已退出。如果脱离原 session 的后代在首次被采样前已脱离受管进程树（例如在两次采样之间完成双重 fork），helper 可能无法观察到它，退出回执不覆盖这类进程。Linux 使用 subreaper 收养，Windows 使用 Job Object。

## 受管 IDE

IDE 由 Daemon 管理 code-server 进程与视图生命周期，相关代码位于 [`internal/ide`](../../daemon/internal/ide/)。IDE HTTP 请求和 WebSocket 数据经 transport 与控制连接复用转发。本地视图取消时，transport 立即让 IDE 流的写入超时，以解除流控阻塞，无需等待对端回帧；请求退出前等待已启动的期限回调结束，再释放视图租约。JavaScript 扩展位于 [`ide-extension/`](../../daemon/ide-extension/)，通过 loopback 桥接与 Daemon 通信，使用 VS Code 公共 API 管理终端、工作区、脏文档、恢复内容与窄屏布局。code-server 随附的 Node 运行 IDE 与 LocalAgent bridge；Daemon 和监管器仍由 `kk-cli` 承担。视图绑定、租约和浏览器入口见 [IDE 模块](ide.md)。

## 开发与验证

需要 Go 1.27.4、`protoc` 和 `protoc-gen-go`。从仓库根目录生成并校验协议：

```sh
daemon/scripts/generate-protocol.sh
daemon/scripts/check-generated.sh
```

Go 工程定向检查示例：

```sh
cd daemon
gofmt -w <changed-files.go>
go vet ./...
CGO_ENABLED=0 go test ./...
```

`MuxIdeCrossLanguageTest` 用真实 Java ↔ Go Noise Mux 和本地 HTTP 上游检查控制帧定界、视图 epoch 拒绝、Range/206、WebSocket 升级结果与半关闭。该测试使用测试身份，不覆盖生产 WebSocket 准入、Daemon 注册或浏览器网关。验证时从仓库根目录运行：

```sh
(
  set -e
  export JAVA_HOME=/usr/local/opt/jdk21
  peer_dir=$(mktemp -d)
  trap 'rm -f "$peer_dir/peer"; rmdir "$peer_dir"' EXIT
  (cd daemon && CGO_ENABLED=0 go test -c ./internal/transport -o "$peer_dir/peer")
  IDE_MUX_TEST_PEER="$peer_dir/peer" mvn -q -pl platform/daemon-server -am \
    -Dtest=GoldenTest,SessionTest,SessionRevisionTest,SessionWireTest,ControlProtocolCodecTest,MuxIdeCrossLanguageTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
)
```

扩展宿主测试使用 Node 内置测试运行器：`node --test daemon/ide-extension/extension.test.cjs`。真实生产链路和浏览器验收入口见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Harness Environment](harness-environment.md)、[内置工具](builtin-tools.md)、[IDE](ide.md)、[Environment Daemon 安装与运行](../operations/environment-daemon.md)。
