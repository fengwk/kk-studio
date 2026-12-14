# Environment Daemon

Environment Daemon 是部署在目标宿主上的 Go 独立进程，负责把 Platform 的能力调用安全地执行在该主机的文件系统、进程与工具链中，并托管 code-server IDE。控制连接只承载协议与数据；连接中断后，进程内已接受的任务仍由同一 Daemon 管理。每个 Environment 使用自己的设置、注册凭据、运行数据与 Daemon 实例。安装与运行入口见 [Environment Daemon 安装与运行](../operations/environment-daemon.md)；模型工具契约见 [内置工具](builtin-tools.md)。

Daemon 源码位于 [`daemon/`](../../daemon/)，由 Go 1.27.4 构建为唯一可执行文件 `kk-cli`；扩展宿主桥接使用 JavaScript，随 IDE 扩展目录一起分发。发行归档复用受管 code-server 的 Node 24 运行 IDE 与 LocalAgent bridge。目标主机无需安装 Go、JDK 或 Node；Bash 与所需语言服务器由宿主提供。

## 启动与本地状态

唯一入口为 [`cmd/kk-cli`](../../daemon/cmd/kk-cli/main.go)。它负责卡片绑定、Daemon 启动及宿主侧短命令；具体卡片布局、选择规则与运行方式见下文。

## kk-cli 卡片与执行期入口

Studio 生成的一条安装命令调用官方安装器，安装器用暂存的 `kk-cli daemon bind --studio <origin> --env <uuid>` 绑定卡片，再发布程序和启动服务。该子命令从非终端 stdin 读取一行绑定码；终端输入时禁用回显。绑定码经验证 Studio 身份的 HTTPS 或受信回环 HTTP 放入 `POST /api/daemon/bind` 请求体，不跟随重定向。指定的 origin 写入本地卡片，并作为 Daemon 唯一连接 origin，不从 `daemonConfig` 读取。卡片存于默认根 `~/.kk-studio/environments/<environmentId>/`。卡片 `daemon.json` 保存 `studioOrigin`、`environmentId`、`environmentName` 和 base64 编码的 32 字节 X25519 公钥 `studioPublicKey`，`daemon.token` 单独保存凭据。POSIX 卡片目录为 `0700`、两文件为 `0600`；Windows 使用受保护的当前用户专用 ACL。替代卡片根由 `--card-root <absolute-dir>` 指定，根目录及其父目录都必须对当前用户私有。

Studio 负责 Environment 配置。`ENVIRONMENT_CONFIG` 只下发代理和供宿主执行共享的 Bash 路径；Daemon 只缓存这份基座配置，缓存不可读或无效时记录警告后忽略。MCP、LSP 与 Local Agent 各自通过 `capabilities` 接收完整配置并报告应用结果，失败时保留各自此前生效的配置。

`daemon bind` 拒绝正在运行的卡片；安装器重装已有卡片时会先停止受管服务，确认运行锁释放后再调用绑定。兑换成功使旧注册凭据失效，CLI 原子替换本地绑定元数据与 token。`kk-cli daemon start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]` 按 UUID 或精确名称选择卡片，重名时使用 UUID；选项都跟在 selector 后。启动取得 `daemon.lock` 后装配并常驻运行。状态目录按卡片隔离；OS 服务调用同一 `kk-cli daemon start` 命令。

发行资源与 `kk-cli` 位于同一个运行时发行目录；code-server 位于 `runtime/code-server/`，IDE 扩展位于 `ide-extension/`，LocalAgent bridge 和 Node 许可证位于 `runtime/localagent/`。安装器以卡片 UUID 管理发行版与 OS 服务。宿主手动调用 CLI 时，使用 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。LSP 安装 helper 与 `ide-recovery list|export|archive` 保持 `kk-cli` 顶层 helper 命名空间，IDE 草稿导出与离线归档仅支持 Linux/macOS，见[本地 IDE 草稿恢复](../operations/environment-daemon.md#本地-ide-草稿恢复)。

执行期命令包括 `space inspect`、`session history|export`、`env list|cp|exec`、`mcp list|call` 和
`plugin list|call`。Local Agent 与 Builtin `shell` 共用该命令面。常规执行期命令通过 `POST /v1/call` 向 `KK_IPC_ADDR` 指定的本机回环地址发送 `{operation, args}`，
以 `KK_EXECUTION_HANDLE` 作为 bearer。Daemon 在本机校验句柄和允许的操作；`mcp` 在本机执行，`plugin` 等转发操作经当前 READY 连接的 `capabilities` 流发送执行 ID、回合 ID、冻结的会话 cwd、操作和参数，不转发 bearer。每次请求单独关联结果，断线不重放。`env list` 输出 `{"environments":[...]}`，条目包含 ID、名称、所有者 ID 和在线状态；未注册的操作返回暂不可用。失败时 CLI 输出简短诊断并以非零码退出。

Builtin `shell` 的 `process.exec` 调用携带 Studio 提供的执行身份时，[`executionipc`](../../daemon/internal/executionipc/)
在内存中签发绑定该调用的随机 256 位句柄。Builtin 从执行身份取冻结的会话 cwd，Local 从冻结的回合计划取 cwd；Daemon 校验它是本机绝对路径并随句柄固定，不使用 shell 或原生进程的当前目录推断。Daemon 把回环地址和句柄注入子进程，在 Bash 登录初始化后将 `kk-cli` 所在目录置于 `PATH` 首位。
调用返回、取消或超时即失效，并取消在途的 IPC 等待；Studio 对每次转发操作独立复核执行状态和当前权限。
IPC 不隔离同一操作系统账号下的进程，句柄不随 Daemon 重启恢复。

### 宿主 MCP 与 Studio 插件工具

MCP 服务由 Studio 配置并在宿主 Daemon 执行；配置中的服务描述显示在提示词中。仅启用的服务会由 Daemon 装配；每个服务可配置调用超时和工具名 include/exclude 过滤。include 非空时只保留列出的工具，再剔除 exclude 中的名称；空 include 不限工具。stdio 服务可指定工作目录，省略时继承 Daemon 进程的当前目录；`~` 与 `~/...` 按 Bash 登录环境中的 HOME 展开。Daemon 用采样的 Bash 登录环境 PATH 解析 stdio 命令，并以该环境启动进程，服务自己的 `env` 值覆盖同名登录环境变量。每个 server 的超时独立覆盖连接、工具列表和调用过程，未设置时为 120 秒。Daemon 通过官方 MCP Go SDK 获取配置服务的工具并调用；CLI 提供 `mcp list` 与 `mcp call` 入口。

MCP 请求只在 Studio 授权仍有效时受理；授权失效会拒绝新请求并取消在途调用。调用发送后连接中断且无法确认结果时，CLI 报告结果未知，不自动重放。`plugin` 在 Studio 按执行 Actor 租用插件，详见[插件工具](plugins.md#执行期插件工具)。

- `kk-cli mcp list [<server>]` 可按服务 ID 筛选；不带筛选时列出已启用服务的工具。结果按服务与工具名排序，输出 TypeScript 风格签名与说明；超过两个可选参数时折叠，`--all-parameters` 展开。`plugin list` 使用对应插件名称筛选。
- `kk-cli mcp call <server>.<tool>` 按服务 ID 与工具名选择工具；包含点号的服务 ID 按最长匹配前缀识别。MCP 服务 ID 与工具名以点分隔。
- `kk-cli mcp call <server>.<tool>` 和 `kk-cli plugin call <plugin>.<tool>` 接受 `key=value`、`--key value`，或单独使用 `--args '<json-object>'` / `--args -`。按 Schema 处理命令行标量，字符串参数保留原文；显式 JSON 保留其类型。字符串与枚举参数的 `@path` 读取本地 UTF-8 文本作为参数值；其他声明为文件的参数通过 Studio 授权的签名 PUT 流式上传文件原件，不把文件内容放入命令行参数。
- 文件参数上传完成并校验 S1 完整状态、大小与 SHA-256 后，调用参数使用操作范围内的 `resource://files/<id>` 引用；数组文件参数使用单项列表。文件传输调用结果未知时，Studio 将输入上传与暂存产出一同保留 5 分钟，到期清理；Studio 节点丢失后由 Storage 的上传到期机制回收。状态查询只读取原操作在 Studio 节点上的短期回执，不重放调用。
- 授权的 staged/session 资源在对应操作范围内保留；Daemon 通过签名 GET 获取资源并校验，再原子发布到受管 Temp。对象存储字节通过直接 HTTP 访问传输，并按已验证元数据校验；输出不包含签名 URL。短文本直接输出；内联图片、音频、二进制、超过 64 KiB 的文本和插件下载物写入冻结会话的 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`，并输出文件的绝对路径。失败信息是 `{target, tool, issue}` JSON。未能确认调用结果时，不自动重放。

## 控制会话与端到端连接

基座协议定义于 [`control.proto`](../../platform/daemon-server/src/main/protocol/control.proto)，Go 生成代码位于 [`internal/protocol`](../../daemon/internal/protocol/)。Daemon 通过已认证的管理 Mux 连接向 Studio 注册，并在该连接上使用 `control` 流进行状态、配置、授权和 P2P 信令交换。控制连接重建后重新注册并协商能力。

Studio 通过 `GRANT_UPDATE` 管理 Daemon 上的授权条目；Daemon 按序应用并以 `GRANT_ACK` 确认。授权条目以对端静态公钥为主体，分别授予连接或特定类型及引用的流权限。每项租约从 Daemon 应用时起按本机单调时钟有效 10 分钟；撤销或到期会关闭相应连接或流。

浏览器或 Daemon 可经 Studio 打开 `relay`，目标由 Environment 与 Daemon 实例标识。端到端 Noise IK 会话在中继承载内建立；对端静态公钥确定连接主体，加密的 Mux `AUTH` 载荷为空，且主体必须持有连接授权。Studio 也可通过控制流中的 `P2P_SIGNAL` 交换 WebRTC SDP；直连建立后使用可靠、有序的 DataChannel 承载同一种端到端 Mux 会话。连接复用优先建立 relay，再尝试 P2P；共享连接按需重连，空闲后释放。

端到端连接上的业务流由授权条目与能力协商共同控制。`EndToEndOpen` 携带流引用、binding epoch 和能力参数；Daemon 校验主体的连接授权、匹配的流授权及能力是否启用，再交给所属能力处理。当前对等流包括优先级 2 的 `file`、`exec`，以及优先级 1 的 `ide-data`。`file` 与 `exec` 的授权引用是操作 ID，`ide-data` 使用视图 ID 和 binding epoch；流协议分别由各自能力定义。`file` 使用 Protobuf `FileOpen`/`FileReply` 并在流中传输文件字节；`exec` 使用 `ExecOpen` 与长度前缀的 `ExecPacket`；`ide-data` 使用 `IdeDataOpen` 建立 VS Code 数据连接。未授权流以 `UNAUTHORIZED` 拒绝，未启用能力的流以 `REFUSED_STREAM` 拒绝。

### `exec` 流契约

`kk-cli env exec --env <Environment UUID> --workdir <绝对目录> -- <cmd...>` 通过本机 IPC 校验执行句柄，向 Studio 申请目标授权。收到目标实例后，源 Daemon 打开 `exec` 流并发送启动参数；ACK 只确认开流，不证明进程已经启动。目标分别返回 stdout、stderr 和结果；有真实退出码时 CLI 使用该退出码。`TARGET_CHANGED` 表示未启动，不在新实例上重发。断线或撤权不是进程退出的证明；Studio 通过 `capabilities` 向原目标实例查询操作回执，不重放命令。

### 能力装配与运行时调度

`internal/capability` 维护能力登记、协商结果及消息和流的路由。Daemon 报告本机登记的能力名称、契约版本和可选运行时构建信息；Studio 返回启用清单。运行时只向已启用能力路由其消息和流，未启用能力的流不予受理。能力协商属于当前连接，重连后重新执行。

生产装配包含 harness 声明的工具能力，以及 `file`、`exec`、`local-agent`、`lsp` 和 `mcp`；检测到受管 code-server 时才登记 `ide`，并报告其运行时构建信息。能力登记声明各自负责的操作、控制消息、Studio 流和对等端流；同一能力基座据此路由和调度执行。

能力配置按 [连接与能力设计 §6.2](../connection-refactor.md#62-路由调用与配置) 发送与确认。

## 能力与宿主资源

Go 能力实现位于 [`internal/coding`](../../daemon/internal/coding/) 与 [`internal/lsp`](../../daemon/internal/lsp/)。文件读写与编辑、查找与检索、命令执行及 LSP 查询均在 Daemon 侧执行。检索由 Go 实现，不依赖外部 ripgrep。文件写入与编辑在提交前先计算完整 review；review 超出传输预算时整次调用在写入前被拒绝，不会留下已改文件却无法送达审批内容的状态。命令执行在进入原生监管器或输出存储之前失败时报告未执行事实，已进入执行后的失败才声明副作用可能发生。能力 Schema 的源是 harness 的 Java classpath 资源，`internal/capability/schemas` 是生成副本；同步脚本比较去掉尾部空白后的文本，Java 一致性测试再按字节校验。完整模型可见说明见 [内置工具](builtin-tools.md)。

### Agent 上下文

`agent.context` 按调用传入的绝对 `cwd` 读取宿主上下文，不执行技能或安装器。技能来自
`~/.agents/skills/*/SKILL.md` 和 `<cwd>/.agents/skills/*/SKILL.md`，使用单一 YAML front matter 文档中的
`name` 与 `description`；同名时项目技能优先。每个技能根最多扫描 512 项、读取 128 个技能，每个技能文件最多
64 KiB。技能根内只允许不越界的相对符号链接。无效或无法读取的单个技能条目记入 Daemon 诊断日志，不返回该技能，也不影响其他技能和规则。Daemon 每次调用重新检查文件和目录，只按文件内容缓存解析后的技能元数据；
修改、替换或删除源文件在下次调用生效。

规则按配置顺序、再按项目顺序返回，连同各自的绝对来源路径。Studio 对缺省的
`builtinAgentsMdPaths` 使用 `["~/.agents/AGENTS.md"]`；空数组 `[]` 禁用全局规则。参数拒绝原始重复条目，Daemon 展开并清理路径后再按规范路径去重，
随后读取列表中的全局规则，最后读取 `<cwd>/AGENTS.md`。不存在的路径跳过；每个规则文件最多 32 KiB。
规则文件读取失败、无效或超限时返回错误，不返回部分上下文。请求和结果字段见
[原子能力目录](harness-environment.md#原子能力目录)。

### 命令执行环境

命令在宿主的非交互登录 Bash 中执行。Daemon 为 LSP 准备登录环境，并将其用于语言服务器发现与启动；每个 LSP server 可独立启用或停用，并按命令、文件扩展名、项目根标记和首个匹配标记选择。Server 自带的 `env` 覆盖登录环境中的同名变量。JDTLS 客户端在内部启用 `extendedClientCapabilities.classFileContentsSupport`。未启用或不可用时，Daemon 保持运行并报告相应状态，文件、命令与检索能力不受影响。

### 原生进程监管

子进程由 [`internal/native`](../../daemon/internal/native/) 的平台监管器管理。POSIX 使用独立 session 与受控 helper 收敛进程范围；Windows 使用 Job Object。工作目录不是文件系统沙箱：进程以 Daemon 运行用户的操作系统权限访问文件。宿主必须提供 Bash 及需要的语言服务器。

命令与检索的较大输出写入宿主 [Temp](../../daemon/internal/temp/)，结果保留有界预览和 `details.textOutput.path`，可用 `read` 分页或 `grep` 检索。文件位于 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`，带执行授权的 shell 使用冻结的会话 cwd，直接调用 `process.exec` 时使用其工作目录，检索使用搜索目录（单个文件则使用其所在目录）。首次创建 `.kk-studio/temp` 时独占创建内容为 `*` 的 `.gitignore`，不改已有文件；工作目录不可写时无法保存完整输出，结果仍提供预览。

Temp 只在 Environment 卡片数据目录的 `temp-manifest-v2/` 保存清单；文件内容保存在各自工作区的受管条目目录。清单使 Daemon 重启后仍能查询发布回执并继续清理。每张 Environment 跨工作目录合计 2 GiB，包含在途预留和 `.part` 中的字节。写入先预留，再校验实际大小和 SHA-256，以不覆盖的方式原子发布；回执记录条目 ID、相对路径、大小、摘要与发布和到期时刻。条目发布 72 小时后不再接受新读取租约。Daemon 启动时及每 30 分钟独立清理，不扫描工作目录；配额不足时，先清理过期条目，再按发布时间从早到晚回收。活跃写入、读取租约和执行持有不会被回收；没有可回收空间则拒绝写入。Local 使用冻结逻辑 cwd 解析规范真实 workspace，并据此校验 Temp manifest、附件与 handoff；原生 runtime 的 cwd 始终保持冻结逻辑值。

受管上传在同一 Temp 清单中按授权方提供的操作键对账。操作键绑定上传者和放置，不是浏览器声明的文件 ID。失败关闭写入即释放预留；已确认发布后，重放只能取得同一条目的结果。清理文件后保留操作墓碑，以便延迟重试和回执对账；这 7 天内阻止旧操作再次发布，到期后由下一次清理移除墓碑。墓碑不占文件配额。读取端按受管条目 ID 从清单打开文件并持有租约，不接受调用者指定路径。

二进制资源通过 [`internal/transport`](../../daemon/internal/transport/) 申请服务端票据并直接传输，不经控制消息承载字节。更新由 [`internal/update`](../../daemon/internal/update/) 负责。受管在线更新会临时暂停监管：先停止受管原生进程并拒绝新启动。若停止受管进程失败、安装器未能准备就绪，或安装器报告失败且 Daemon 仍在运行，则恢复监管；成功交接后保持暂停。监管器关闭（`Close`）后不可恢复。

### LocalAgent

[`LocalRuntimeHost`](../../daemon/internal/localagent/) 为每个回合启动一个单独监管的 Node 24 [bridge](../../daemon/localagent-bridge/README.md)。bridge 通过 OAR 按原生会话 ID 恢复历史；只有在首次投递 prompt 前恢复失败且已准备好 handoff 时，才可改开新会话。Daemon 为受管回合签发临时 IPC 句柄。逻辑终态使句柄失效；只有原生监管层能独立确认进程范围退出。中断被接受、Daemon 失联和重启都不构成退出证明。

Studio 在当前 READY owner 节点使用 `EnvironmentLocalTurnClients`。`capabilities` 上传冻结计划与原始启动授权，用同一执行身份对账，重连不更新原授权。Daemon 先持久接受再启动进程；同一已接受计划只返回状态。Studio 在原路由记录 START offer 后不会重发：即使随后的 ATTACH 空查也不是未启动证据，Worker 通过 `ATTACH(seal_if_unstarted)` 请求 Daemon 持久封存迟到 START 后取得证明。结果以 `no_start_evidence` 明确区分 `DEFINITIVE_REJECTION`（原路由明确拒绝，包括直接启动缺少必需 handoff 的 `HANDOFF_UNAVAILABLE`）、`SEALED`（持久禁止该授权之后启动）和 `PRE_PROCESS_FAILURE`（已接受但宿主确知未创建进程范围）。缺少必需 handoff 在调用宿主前明确拒绝；原生恢复的 fresh fallback 只有在 prompt 尚未投递且 fallback 已准备有效时才可选用。普通空查仅能在原实例/路由、授权启动窗口内用于首次 START；换路由空查、过期记录或不确定结果都不证明未启动。ATTACH 对账先于订阅；记录不确定或无法确认时不重发原输入。

Studio 打开 `agent-turn` 流时传回合、执行、epoch 和已提交 cursor。连接断开不停止原进程；同源、连续的正文才可补发。客户端读到事件不产生 ACK；调用方提交 Entry 与 cursor 后显式确认。Daemon 收到 ACK 才推进确认游标。逻辑终态和带确认标志的退出回执是独立事件；正文缺口时状态回执仍可对账，缺口本身不能作为游标或退出证据。

卡片数据目录的 `local-turns/<turnId>.json` 是 owner-only、逐回合原子写入的 journal。最多保留 128 条记录，未 ACK 事件正文预算 1 MiB，单记录硬上限 4 MiB；Daemon 会先等待读取方 ACK 释放空间，超过有限等待仍无进展时才裁剪旧正文并显式报告缺口。终态与退出事实独立于可回放正文保存。非活跃记录保留 24 小时；悬而未决的旧记录过期不代表退出。journal 严格解码与校验，不迁移旧格式；损坏、读取或持久化失败是启动错误，不重发 prompt，也不伪造退出。

Local 计划中的 Temp entry ID/文件名由 Daemon 对照本机 Temp manifest 与规范 workspace 验证，生成宿主绝对路径供原生输入使用；无效或不可用的普通附件列为 unavailable。恢复只按 journal 保存的 manifest 身份（entry ID、文件名、规范 workspace）核对清单，不读取文件或解析 cwd；manifest 条目缺失或身份不符时发出警告并逐项 prune。文件已删除或工作区已移动但条目仍在 manifest 中，不阻止恢复，该 pin 仍可能计数并受持有保护，直到确认退出或记录到期。bridge 在进入 journal 前将工具输出投影为至多 4 KiB 文本（图片以 `[image omitted]` 占位并计数，其他块只计数），不存图片 base64。Studio 的 Local 投影最多记录 512 次工具调用元数据，输入预览限 1 KiB，工具输出文本预览总预算 256 KiB；超限只缩减/省略工具细节，不裁剪助手文本或文本推理，也不因该投影限额制造 `HISTORY_GAP`。

START 实际取得的 Temp pin，以及已接受或结果未知的 STEER 请求实际取得的 pin，持有到受管范围确认退出，而不是到逻辑终态、Abort 或连接断开。START 持有与接受证据同次持久化；STEER 则在派发前将持有与待对账回执同次持久化。确定拒绝或未投递时清除对应请求的持有，结果未知则保留必要持有。Daemon 对 STEER、ANSWER、ABORT 统一分类：`accepted`、`answered`、`declined` 为已接受；`rejected`、`unsupported` 为确定未接受并清除题目占用及该请求持有；`unknown`、缺失或未知 kind 均为 `DELIVERY_UNKNOWN`，保留题目占用及已取得的持有，并拒绝同题新 request ID。确认退出或记录清理后释放；普通 Temp 到期和配额清理不会回收被执行持有的条目。

macOS 的原生 helper 每 200 ms 通过 sysctl 对受管根采样，以 PID 与启动时间登记已观察的后代，包括改变 session 或进程组的进程。回收需确认原 session（含其进程组）和所有已登记后代均已退出。如果脱离原 session 的后代在首次被采样前已脱离受管进程树（例如在两次采样之间完成双重 fork），helper 可能无法观察到它，退出回执不覆盖这类进程。Linux 使用 subreaper 收养，Windows 使用 Job Object。

## 受管 IDE

IDE 能力仅在受管 code-server 可用时登记。Daemon 管理 code-server 与视图；Studio 经 `ide-http` 流转发 IDE HTTP 请求，已授权的浏览器通过 `ide-data` 对等流建立视图数据连接。实现位于 [`internal/ide`](../../daemon/internal/ide/)；JavaScript 扩展位于 [`ide-extension/`](../../daemon/ide-extension/)，通过本机桥接与 Daemon 通信。视图绑定与浏览器入口见 [IDE 模块](ide.md)。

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
