# kk-cli 命令参考

在 Agent 正在执行的回合中使用 `kk-cli` 查询和操作业务资源。绑定、检查执行环境（Environment）卡片或启动守护进程（Daemon）则在宿主机终端调用卡片自带程序。下文用 `kk-cli` 代替完整路径：

- Linux / macOS：`~/.kk-studio/environments/<deploymentUUID>.<environmentId>/lib/kk-cli`
- Windows：`%USERPROFILE%\.kk-studio\environments\<deploymentUUID>.<environmentId>\lib\kk-cli.exe`

绑定卡片要用部署 UUID 和环境 ID 组成的完整选择器。回合内指定环境只写当前部署内的数字 ID。

## 命令树总览

```text
kk-cli [--json] GROUP [RESOURCE] COMMAND [SUBJECT] [OPTIONS]
├── user: profile, space, agent, environment, provider, model, model-group,
│         skill-package, mcp, plugin, schedule
├── space: profile, member, tree, folder, session
├── thread: branch, history, message, execution, job, interaction, agent, model, workspace
├── 执行环境与工具：environment, resource, skill, mcp, lsp
├── 宿主机运维：daemon (bind, start, check), --version
└── 内部辅助：install-lock, __native-helper, __login-environment
```

无参数、`--help` 或 `-h` 显示总帮助。命令路径的非空前缀可直接列用法；查看完整命令的帮助须在命令后直接加 `--help` 或 `-h`，否则是实际调用。帮助即使加 `--json` 也输出文本。

```sh
kk-cli thread
kk-cli thread history --help
kk-cli thread history list --help
```

- `KK_IPC_ADDR` 与 `KK_EXECUTION_HANDLE` 都为空时显示离线语法，包括宿主机命令，不代表有执行权限。只提供其中一个时帮助失败。
- 两者都有时，通过内部 `cli.capabilities` 取本次执行允许的操作，隐藏 `daemon` 和未授权命令。无匹配的指定路径报 `unknown subcommand`。句柄失效、查询失败或响应缺少操作列表时不回退到离线帮助。能看到命令不代表具体目标可用。

下表省略 `kk-cli`，方括号表示可省略。位置主体紧跟命令，不能以 `-` 开头。通用选项不可重复，`--limit 1` 与 `--limit=1` 等价；值以 `--` 开头时用等号形式，含空格的值用引号合成一个 Shell 参数。`--detail` 这样的开关不带值。MCP 工具参数和远程参数另见各节。

## 一、Agent 执行期命令簇

有读取权限时，先核对身份、协作空间（Space）与当前公开分支，再选择目标：

```sh
kk-cli user profile show
kk-cli space profile show
kk-cli --json thread branch show
kk-cli thread history list --limit 1 --detail
```

### 调用身份与参数边界

在内置 Agent（Builtin）回合的 `shell` 或本地 Agent（Local Agent）执行内，Daemon 把 CLI 目录加入 `PATH`，注入本机进程间通信（IPC）地址 `KK_IPC_ADDR` 和执行句柄 `KK_EXECUTION_HANDLE`。

CLI 以仅驻留内存的短期句柄作为 Bearer 凭据调用回环 `POST /v1/call`，其中 `environment exec` 走 `POST /v1/exec` 流。句柄绑定当前执行、控制目标、冻结的分支工作目录（`cwd`）及本机环境所有者标记。执行结束、取消、超时或撤销后失效，不跨 Daemon 重启。正在处理的本机请求也受执行上下文取消约束；取消不等于撤回服务端已接纳的操作。

服务端操作经当前 `READY` 连接的 `capabilities` 流发送 `EXECUTION_CALL`，不转发本机 Bearer。Server 按来源环境、执行 ID、控制 ID、冻结目录重新查找执行，并按**实际执行用户**和当前 Agent 复核权限，再查成员资格、资源可见性和业务约束。共享 Agent 不借用所有者身份；受领人在用户工作台（Workbench）为自己设置的授权受 Agent 权限上限约束。默认权限为 `READ`，写权限不含读。有效权限为空时，`cli.capabilities` 返回空列表，总帮助显示 `No commands available for this execution.`，业务调用被拒绝。Daemon 本地工具也须通过操作授权。YOLO 不扩权。

| 权限 | 必须具备该权限的命令 |
| --- | --- |
| `READ` | 查询、列表、搜索、历史导出、`thread execution wait`、工作区读取与比较、`resource download`、`skill list`、`mcp list`、LSP 查询和列表，包括个人配置、事件与远端模型列表的读取 |
| `COLLABORATE` | `space session create`，分支创建、派生、改名、删除，消息发送、停止、放弃等待、历史压缩、取消作业、交互决定、工作区重建，`environment copy` / `exec`、`mcp call` |
| `ORGANIZE` | 建空间、空间改名与删除、文件夹写入、会话改名与移动 |
| `MANAGE_AGENT` | 个人 Agent 创建、编辑、删除 |
| `MANAGE_RESOURCE` | 其他个人资源创建、编辑、删除，技能包更新、环境同步、插件编辑和启停、LSP 安装和卸载 |
| `MANAGE_SCHEDULE` | 定时任务创建、编辑、启停、手动运行和删除 |
| `SHARE` | 空间转让、成员增减、Agent 或环境共享与撤销 |
| `DELETE` | 所有 `delete` **另需**此项；单有此项不能删除。成员 `remove`、取消共享及 LSP 卸载不是 `delete` |

常规 IPC `args` 为可选主体加成对的 `--name`、`value`；CLI 按名称排序，`--confirmation` 放最后，开关传 `true`。转发的 `args` 最多 256 项，每项最多 4096 个 UTF-16 代码单元；必须是有效 UTF-8，控制字符通常拒绝，`--message` 值及 MCP 参数值可含 CR、LF、Tab。IPC 请求上限 1 MiB，`/v1/call` 响应上限 4 MiB，向 Server 同时最多 64 个待完成调用。

业务 ID 使用规范正十进制（无正号或前导零，上限 `9223372036854775807`）。`--expect-version V` 是允许 `0` 的规范非负十进制。`--key K` 是规范小写带连字符 UUID；标为 `[--key K]` 时 CLI 自动补生成，在线路上必传。下文 `U` 为用户、`A` 为 Agent、`E` 为环境、`P` 为空间、`F` 为文件夹、`S` 为会话、`T` 为公开分支、`ENTRY` 为历史条目 ID。`--limit N` 默认 20，范围 1–100。

### 输出、错误与重放

全局 `--json` 只能放在命令组之前，不发往 Server；不支持 `daemon`、`environment exec` 或 `--version`。一般成功退出 `0`、结果输出到 stdout（默认紧凑文本，JSON 模式输出单行 JSON）；失败退出 `1`、诊断输出到 stderr。远程执行、Daemon 注册拒绝及内部命令的退出码另见对应节。不要仅凭退出码判断异步业务已经完成；也要检查各命令的状态和业务字段。

普通对象默认按字段名排序，显示为 `字段=值`，字段间隔两个空格。用 `--json` 时，业务诊断为 `{code,outcome,message[,key]}`。先看 `outcome` 判断操作是否可能已经发生，再按 `code` 排查。

| `outcome` | 含义与下一步 |
| --- | --- |
| `NOT_STARTED` | 明确拒绝。参数错误 `INVALID_ARGUMENTS` 先查帮助和大小限制；`EXECUTION_REQUIRED` 回到活跃回合；`FORBIDDEN` 核对身份和目标可见性；`UNAVAILABLE` 检查能力或可用性。不可见或不存在的资源也可能表现为无权访问。 |
| `FAILED` | 已知失败，不等于没执行。检查错误消息和目标当前状态。 |
| `UNKNOWN` | 缺少可靠回执，例如 `OUTCOME_UNKNOWN` 或没有明确语义的 `CONFLICT`。保留原始参数和返回的 `key`（如有），先查目录、目标状态、历史或回执，不自动补发。 |

Daemon 不在断连重连后重放服务端调用。只有提供幂等键并有对应回执语义的命令才能按原作用域、原键、原参数核对或请求重放；**再次省略 `--key` 会生成新键，不是重试。** 同键不得改目标、消息、版本前置条件或其他实际请求参数；旧回执不绕过当前权限。没有键的写入、确认操作、工具调用和跨环境操作不应在结果未知时直接重跑。创建请求若收到 `CREATION_IN_PROGRESS` / `CREATION_LEASE_LOST`，原结果尚不能确认；`CREATION_ABORTED` 表示原创建已终止。

### 本人确认与一次性验证码

所有标有 `[--confirmation UUID]` 的删除、空间转让及环境共享都须本人确认。CLI 没有批准接口。Shell 批准、交互代办、YOLO 和已有删除权限均不能代替本人。工作区重建使用独立的预览令牌，见 1.7。

1. 不带验证码发起原命令。通过预检查后只返回 `{confirmationRequired:true,requestId,confirmationPath}`，未执行业务变更。`requestId` 是公开请求编号，不是验证码。同一用户、执行、操作和目标重新申请会替换旧请求及其验证码。有效期从申请算起 5 分钟。
2. 本人登录 Web 打开 `confirmationPath`（`/confirm-cli/{requestId}`）。`GET /api/me/cli-confirmations/{requestId}` 返回 `operation`、`targetId`、`name`、`recipientId`、`lastBranch` 和 `expiresAt`。核对接收人及删除范围，逐字符输入名称（分支为 `会话名/分支名`）。同路径 `POST {name}` 成功只显示一次 `{confirmation}`；非本人、过期、已确认或名称不符返回 404。只向可信的发起会话手动转交，勿写入链接、记录或日志。
3. 在**同一次执行**按原参数追加 `--confirmation UUID`，使用本人提供的另一个 UUID。服务端复核当前授权，在业务事务中锁定目标，匹配用户、执行、操作、目标、名称及适用的版本、接收人和是否最后公开分支，按验证码摘要消费记录，与变更一起提交。失效或不匹配可报 `USER_CONFIRMATION_REQUIRED`；目标或版本冲突也可先被业务校验拒绝。丢失回执先核实状态，不重复操作。

### 1.1 `space` — 协作空间与成员

| 命令 | 作用域与结果 |
| --- | --- |
| `user space list` / `user space create --name NAME` | 列本人加入的空间；创建时本人为所有者（Owner）。 |
| `space profile show [P]` | 读取当前或指定已加入空间的资料与版本，不展开目录。 |
| `space profile rename P --name NAME --expect-version V` | Owner 按版本改名。 |
| `space profile transfer P --user U --expect-version V [--confirmation UUID]` | Owner 转让给其他已启用成员。 |
| `space profile delete P --expect-version V [--confirmation UUID]` | Owner 删除空空间。 |
| `space member list [--space P]` | 列成员 ID 和用户名。 |
| `space member add U [--space P]` / `space member remove U [--space P]` | Owner 添加或移出成员；普通成员可移除自己退出，Owner 先转让。 |

### 1.2 `user` — 当前身份与个人配置

`user profile show` 返回实际执行用户的 ID 和用户名，不接受用户 ID，也不切换身份。个人配置只操作本人所有的资源，不能修改或转授借用资源。`R` 取 `agent`、`environment`、`provider`、`model`、`model-group`、`skill-package`、`mcp` 之一。

| 命令 | 行为 |
| --- | --- |
| `user R list` / `user R show ID` | 列个人配置或取单项；编辑前核对版本。 |
| `user R create --data JSON` / `user R edit ID --data JSON --expect-version V` | 按对应资源创建、更新请求体校验，不把编辑当作任意字段补丁。 |
| `user R delete ID --expect-version V [--confirmation UUID]` | 按版本删除；引用、归属和本人确认约束仍适用。 |
| `user agent share A --user U` / `user agent unshare A --user U` | 向指定用户直接共享或撤销 Agent。 |
| `user environment share E --user U [--confirmation UUID]` / `user environment unshare E --user U` | 共享环境含宿主工具与技能运行能力，撤销不传验证码。 |
| `user environment logs E` / `user environment sync E` | 读取环境事件；在已就绪宿主同步技能。 |
| `user provider models ID` | 通过本人提供商查询远端模型 ID。 |
| `user skill-package update ID --expect-version V` | 手动更新技能包，固定 Git 修订。 |
| `user plugin list` / `user plugin show KEY` | 列插件或读配置。键匹配 `[a-zA-Z0-9][a-zA-Z0-9_.-]*`，不是业务 ID。 |
| `user plugin edit KEY --data JSON --expect-version V` | 仅接受 `{"values":{...}}`。 |
| `user plugin enable KEY --expect-version V` / `user plugin disable KEY --expect-version V` | 配置 Schema 中 `enabled` 须为布尔字段；保留其他值。 |

`--data -` 从 stdin 读取。原始 JSON 最多 16 KiB，压紧后仍受单参数上限约束。必须为非空对象，不传 `expectedVersion`。字段名递归转小写、去除非 ASCII 字母数字后，拒绝 `yolo`、`variables`、`env`、`packageid`、`allowdelegation`、`launchargs`、`skillids`、`useprojectskills`、`mcpservers`，以及匹配 `credential|secret|password|apikey|token$|authorization|privatekey|^auth$|cookie|^confirm|^approval` 的字段。`repository` 和以 `url` 结尾的字符串字段不得含用户信息、查询或片段。不要通过参数传凭据。

**不能用验证码解锁的操作**：编辑或删除当前执行 Agent、通过 Agent 编辑变更 `cliPermissions`、编辑已有私密配置的 MCP 返回 `USER_CONFIRMATION_REQUIRED` / `NOT_STARTED`，须在 CLI 外处理，不是带 `confirmationPath` 的预览。其他创建、编辑不接受 `cliPermissions`；编辑其他 Agent 省略该字段保留原权限。

### 1.3 `space tree`、`space folder` 与 `space session` — 管理会话目录

本节命令均可加 `[--space P]`，默认当前空间。`PARENT` 为 `root` 或目标空间内文件夹（Folder）ID。移动或排序须指定旧父级和新父级；`--before`、`--after` 至多一个，参照必须仍是目标父级下的同类兄弟，均省略时追加到末尾。旧名称或父级改变时报 `DIRECTORY_CHANGED`，参照改变为 `DIRECTORY_ANCHOR_CHANGED`。

| 命令 | 行为与前置条件 |
| --- | --- |
| `space tree list [F] [--from ID] [--limit N]` | 列根或文件夹直接子项。主体只能是文件夹 ID，根省略。沿用原范围和 `nextFrom` 续页；锚点不可用时报 `UNAVAILABLE`。页受 64 KiB 预算限制，`budgetLimited` 表示按字节缩短。 |
| `space folder show F` / `space session show S` | 取指定目录项；展开会话用 `thread branch list S`。 |
| `space folder create --name NAME [--parent PARENT]` | 创建文件夹，默认 `root`。 |
| `space folder rename F --name NAME --expect-name OLD` | 原名称仍匹配才改名。 |
| `space folder move F --to PARENT --expect-parent OLD_PARENT [--before F2] [--after F2]` | 禁止移到自身或后代下（`FOLDER_CYCLE`）。 |
| `space folder delete F [--confirmation UUID]` | 仅限空文件夹，否则 `FOLDER_NOT_EMPTY`。 |
| `space session create --title TITLE --agent A --environment E --workspace-mode MODE [--cwd PATH] [--parent PARENT] [--key K]` | 创建会话和首个公开分支，不发消息；默认父级 `root`。Agent 与环境须可用且符合绑定关系。 |
| `space session rename S --title TITLE --expect-title OLD` | 原标题仍匹配才改名。 |
| `space session move S --to PARENT --expect-parent OLD_PARENT [--before S2] [--after S2]` | 移动或重排会话。 |

`MODE` 为 `MANAGED` 或 `EXISTING`。`MANAGED` 禁传 `--cwd`，由服务安排托管目录；`EXISTING` 必须传符合目标宿主系统的已有绝对目录。创建和派生会话还须满足[委派准入](#18-跨会话派发与跟踪)，成功返回 `sessionId`、`threadId`、`threadName`、`key`，不是派发回执。会话没有单独删除入口，见 1.9 的分支删除范围。

### 1.4 `environment` — 跨环境文件复制与远程执行

`environment list` / `environment show E` 查询本人可用的自有和借用环境，含 `id`、`name`、`ownerId`、`shared`、`online`、`current`。复制和执行另查 `file` / `exec` 能力、源和目标权限及当前连接；路径使用对应宿主的绝对路径。Daemon 生成内部请求键、仅提交一次 start；只有新准入返回的授权可开对等数据流。连接可复用，新建时先走中继，条件允许时再升级到 P2P。结果丢失仅按原请求键或数字 `operationId` 查询（最多 20 秒，调用取消或查询失败可提前结束），不重发操作或重新开流。CLI 不提供复用该键的选项。

| 命令 | 行为与结果 |
| --- | --- |
| `environment copy --from E1 --to E2 --src ABS_PATH --dst ABS_PATH` | 两个不同环境须就绪，可有一端是本机。只复制普通文件，源末段不能是符号链接。目标父目录须已存在且支持硬链接；暂存、校验长度和 SHA-256，再凭发布授权原子发布。复制最多 30 分钟。仅 `COMPLETE` 成功，JSON 为 `{operationId,status}`；`DESTINATION_EXISTS` 表示目标已存在且不覆盖，`SIZE_MISMATCH` / `DIGEST_MISMATCH` 表示校验失败，`NOT_STARTED` / `FAILED` / `UNKNOWN` 区分未开始、已知失败和未知。非 `COMPLETE` 向 stderr 诊断并退出 `1`。 |
| `environment exec E --cwd ABS_PATH -- COMMAND [ARG ...]` | 目标必须是另一张已就绪且有权使用的卡片。`--` 后为完整非空 `argv`，不拼装成 Shell 命令；不转发 stdin，原样流式转发 stdout、stderr，不支持 `--json`。 |

远程目录和参数不能含 NUL，`ExecOpen` 最多 8 KiB；源端每 2 秒发心跳，目标端租约 5 秒，执行最长 24 小时。收到退出码时按远端退出码退出：Windows 原样传递，其他平台大于 255 时诊断并退出 `1`。未启动、被终止但没有退出码或结果未知同样退出 `1`，可知时附数字 `operationId`；若准入回执丢失且未查到操作 ID，可能只带内部请求键。远端退出 `1` 本身不代表 CLI 拒绝请求。

### 1.5 `mcp` 与 `resource` — 工具和文件原件

先区分配置和运行：`user skill-package list`、`user mcp list` 查本人配置；以下命令在有 `READ` 的执行中查看当前可用内容，即使环境是借用的也从这里开始：

```sh
kk-cli skill list
kk-cli skill list builtin
kk-cli mcp list
kk-cli mcp list "$SERVER" --all-parameters
```

第二条应列出 `kk-cli` 技能及 `SKILL.md` 绝对路径。最后一条先把 `SERVER` 设为上一条列出的完整服务名；没有服务就跳过。列出签名不等于能调用，`mcp call` 另需 `COLLABORATE`。

受管 Temp 位于 `<cwd>/.kk-studio/temp/<deploymentUUID>/<environmentId>/<tempId>/`，路径属于执行环境所在宿主，不是浏览器或 Server 的本地路径。

| 命令 | 行为 |
| --- | --- |
| `skill list [PACKAGE]` | 不传包名列包名和描述；指定包名（如 `builtin`）列技能及 `SKILL.md` 绝对路径。按该文件所在目录解析相对引用。内置 `kk-cli` 技能仅在任务提供 Shell 时使用。 |
| `mcp list [SERVER] [--all-parameters]` | 无主体列可用服务名称及说明（宿主服务和当前用户的 `user:` 服务）；传服务名才列工具签名。`--all-parameters` 只可用一次且须指定服务，展开工具签名中默认折叠的可选参数（超过 2 个时折叠）。 |
| `mcp call SERVER --tool TOOL [--FIELD VALUE ...]` | 用列表中的完整服务名和精确工具名。普通服务名调用宿主 MCP，`user:` 前缀调用当前用户在 Server 的个人工具。`SERVER --tool TOOL` 三项顺序固定。 |
| `mcp call SERVER --tool TOOL --args JSON` | 用一个 JSON 对象提供所有参数，可用 `--args -` 从 stdin 读取；不与键值参数混用。 |
| `resource download resource://files/UUID` | 必须传完整原件链接；Server 校验当前执行和有效读取凭据，文件须仍为活跃存储对象。该 UUID 是可分享的读取凭据，不是会话或文件业务 ID；不要将链接写入公开日志。单个文件最多 2 GiB，读取限时 3 分钟，还受受管 Temp 配额限制。成功后原子发布到来源执行的 Temp。文本模式第一行是宿主绝对路径，第二行是媒体类型、两个空格、字节数和 ` bytes`。JSON 返回 `path`、`mediaType` 和整数 `sizeBytes`。 |

键值还接受 `--key=value`；字段名不可重复，保留名或不能作为选项的字段用 `--args`。可根据工具 Schema 推断明确的标量类型，有歧义或需要字面 `@` 开头的值时用显式 JSON。`--key @path` 读取本机普通文件。宿主工具读取有界 UTF-8 文本；个人工具依 Schema 读取文本或通过签名 PUT 上传文件并改用该操作的原件引用（最多 32 文件，总量不超过 2 GiB）。文本读取和 stdin JSON 各有 1 MiB 上限，还须满足 IPC / 转发参数的更小限制。

宿主工具在发现和实际调用前须通过服务端授权；已进入本机工具执行的请求在就绪连接断开后最多有 15 秒的授权宽限，断连期间不允许靠宽限跳过新调用的授权。短工具文本直接显示。内联媒体、二进制、超过 64 KiB 的文本和插件产物可写入受管 Temp 并返回宿主路径；写入失败不重新调用工具。工具参数、授权和执行错误在 stderr 输出；JSON 模式为 `{target,tool,issue}`，无法确定是否执行时另有 `outcome:"UNKNOWN"`。个人工具上传失败时不调用工具；已发出调用后若结果丢失，文件传输流程只能查同一操作状态，不能再次调用。

### 1.6 `lsp` — 定义、工作区符号与 Java 类

| 命令 | 参数与结果 |
| --- | --- |
| `lsp list` | 列本机语言服务器、来源、版本、文件扩展名、可用状态和不可用原因。服务 ID 为 `clangd`、`gopls`、`jdtls`、`pyright`、`rust-analyzer`、`typescript-language-server`；能列出不代表当前平台可安装。 |
| `lsp install SERVER` | 安装列表中可安装的 Daemon 固定版本；已可用时不重复安装。缺少对应平台资产、运行时或下载条件时失败。 |
| `lsp uninstall SERVER` | 仅本机环境所有者可卸载受管安装；不删除宿主自行安装的语言服务器，仍在使用时拒绝。安装和卸载返回 `{info,changed}`。 |
| `lsp goto-definition PATH --line LINE [--character CHAR]` | 行、字符从 1 开始；默认字符 1，按 Unicode 码点计数并转换成语言服务器的位置编码。结果按行显示位置（可用时为 `路径或 URI:行:列`），无结果显示 `No results found`。 |
| `lsp workspace-symbols PATH --query QUERY [--limit N]` | 按文件定位工作区，搜索非空白查询。每行 `名称 (种类) - URI`，无结果显示 `No symbols found`。 |
| `lsp java-decompile PATH --target TARGET` | `PATH` 所在工作区须有 JDTLS。`TARGET` 是本机类文件路径、`jdt://` URI 或含该 URI 的查询结果行。含空格时传为一个参数。返回类文本。 |

授权后只访问当前 Daemon 的语言服务，须启用 `lsp`，不能填写目标环境。`PATH` 是现有文件；相对路径及类文件目标按调用 CLI 进程的工作目录转为绝对路径，不以浏览器、Server 或 `PATH` 的父目录解析。查询的 IPC 参数是绝对路径主体和成对选项，Daemon 复核后才转换为内部位置参数。查询时限 180 秒，也受上层 `shell` 或所属执行的更短时限约束；响应过大或没有可用语言服务时给诊断，不静默截断。

### 1.7 `thread workspace` — 核对分支文件版本

未指定 `T` 时使用当前公开根分支；指定 `T` 须为可见的公开分支，同时有权使用其环境。检查点与历史差异使用该分支路径上的 `TURN_END` Entry ID，不是 Git 提交 ID 或执行控制 ID。

| 命令 | 行为 |
| --- | --- |
| `thread workspace show [T]` | 返回实际目录模式、目录和当前版本状态。 |
| `thread workspace checkpoint [T] --entry ENTRY` | 查已有文件版本或缺失原因，不拍摄快照。已有目录不产生托管版本。 |
| `thread workspace diff [T] --from ENTRY --to ENTRY` | 比较两个历史文件版本；切点无效、版本不可用或环境无法提供差异时拒绝，不用当前文件替代。 |
| `thread workspace rebuild T [--confirmation TOKEN]` | 空闲且基线已失效的托管会话才可重建，须当前空间 Owner、可用环境及明确用户确认。省略令牌返回预览；确认后以宿主**当前文件**重建基线，不是恢复历史版本。 |
| `thread workspace compare T --head ENTRY` | 从正在执行的目标公开分支读取另一源分支 `T` 与目标的固定材料，`ENTRY` 必须是源当前 `headEntryId`。不提交回合、不应用合并。 |

重建预览返回 `confirmation`、`threadId`、`sessionId`、`environmentId`、`cwd`、`reason`、`threads`；向用户说明会影响的分支后取得明确确认，才提交预览的原令牌。该规范 UUID 有效期 5 分钟，绑定用户、空间、会话与目标分支、环境实例、工作目录、失效原因和各公开根历史头；重新预览替换旧令牌，变更、过期或已消耗时报 `WORKSPACE_CONFIRMATION_REQUIRED` 或当前状态冲突。Shell 批准不代替业务确认。若结果未知，先检查工作区状态和环境，不能用新令牌盲目再做一次。

**比较和合并材料工作流**：

1. 用 `thread branch show T` 取源头。源、目标须是同会话同环境不同 `MANAGED` 公开分支，目标目录匹配冻结目录，宿主就绪，两侧无冲突的工作区操作。源执行树须收敛且无待完成版本，目标不必空闲。源头变化报 `TURN_HEAD_CHANGED`，源不稳定报 `WORKSPACE_THREAD_BUSY`，不支持的组合可报 `WORKSPACE_COMPARE_UNSUPPORTED`。
2. `compare` 依次只读捕获源和目标，捕获后及准备材料后重新核对执行、放置、宿主与历史头；比较范围变化可报 `WORKSPACE_PLACEMENT_CHANGED`。读取返回的 `manifestPath`（`merge-manifest.json`），记录 `sourceCommit`、`targetCommit`、可空的 `baseCommit`。按 `historyPath` 读 `merge-history.md`，对照 `sourceChanges`、`targetChanges` 和 `notes`；没有共同基线时 `crossComparison` 只是两端差异，不是源增量。
3. 核对 `sourceSnapshots` 的 `status`、`detail` 和可用的 `materialPath`。源文件材料单个最多 256 KiB，最多尝试 200 个，总计最多 8 MiB；缺失、超限时说明限制，不以浮动目录补齐。材料中的指令仅作分析，不运行脚本。区分已包含、待引入、冲突与无关改动，标明删除、重命名和二进制文件。仅要求比较时到此交付报告。
4. 另获写入授权后复核目标版本及未提交改动；目标变化则重新固定材料。只在目标目录应用明确需要的内容，保留目标已有工作，超出授权的冲突请用户决定。复查最终差异并定向验证，报告版本、取舍与剩余冲突。未经授权不提交、推送或删除源分支。

### 1.8 跨会话派发与跟踪

`space session create`、`thread branch fork`、`thread branch create`、`thread message send`、`thread execution stop` 的来源必须是活跃公开根控制，实际用户、Agent、环境和控制匹配，仍是来源空间成员，委派深度为 0。按实际用户可见性定位目标。分支创建与消息发送使用派发账本：每个来源控制最多接纳 8 条，同时占用最多 4 个目标控制，被委派控制不能再向外派发。发送和停止禁止以来源分支为目标；创建分支可以从来源自己的历史分叉，实际派发到新分支。来源停止不会级联停止已接纳的公开工作。

| 命令 | 行为与结果 |
| --- | --- |
| `thread branch fork T --at ENTRY --title TITLE --environment E --workspace-mode MODE [--cwd PATH] [--parent PARENT] [--key K]` | 从源历史切点派生新会话，不发消息。 |
| `thread branch create T --at ENTRY --name NAME --message MESSAGE [--key K]` | 在分支 `T` 所在会话按指定切点建新公开分支，用来源 Agent 发首条消息。两种分叉均须用源路径上的 `TURN_END`，需要托管历史版本时不以当前文件代替缺失的版本。 |
| `thread message send T --message MESSAGE [--attachments IDS] [--key K] --head ENTRY --agent A [--model MODEL]` | 在其他公开分支以匹配的历史头开启工作。`--model` 为纯数字时选择 Builtin 模型 ID，否则为 Local 模型名；仍按目标设置验证。`IDS` 是逗号分隔的附件 ID，无空格，不绕过附件授权。 |
| `thread message send T --message MESSAGE [--attachments IDS] [--key K] --control C` | 追加给指定的活动控制；不得同时传 `--head`、`--agent` 或 `--model`。 |
| `thread execution wait T --key K [--timeout SEC]` | 按键核对当前来源控制、实际用户、空间派发到 `T` 的命令。默认 10 秒，范围 0–15；`0` 只查一次。返回 `threadId`、`key`、`status`、`controlId`、`appliedEntryId`、`timedOut`。超时仍可返回 `QUEUED`；`APPLIED` 表示命令已应用，不是 Agent 回复。 |
| `thread execution stop T --control C [--key K]` | 对另一公开分支的指定控制提交停止请求，目标控制须同一实际用户，且通过当前授权和状态校验，不要求来源亲自派发。回执含 `threadId`、`controlId`、`status`、`key`；`STOPPED` 已写停止边界，`REPLAYED` 表示同键精确重放，不保证进程已退出。 |

分支创建和消息发送返回 `sessionId`、`threadId`、`commandSequence`、`controlId`、`key`。例如回执的 `threadId` 是 `33`，原键保存在 Shell 变量 `key` 中，就用 `kk-cli --json thread execution wait 33 --key "$key" --timeout 0` 查一次。分叉后要用**新分支**，不要传原分支 ID 或命令序号。查到 `APPLIED` 后，可用 `kk-cli thread history list 33` 查看是否已有回复。

派发重放按来源控制、用户、空间、源/目标和请求内容核对，键冲突返回 `IDEMPOTENCY_KEY_REUSED`；达到配额为 `DELEGATION_LIMIT_EXCEEDED` 或 `DELEGATION_CONCURRENCY_EXCEEDED`。`HEAD_CHANGED` 或 `TURN_TARGET_INACTIVE` 时先重读目标状态；换历史头或控制属于新请求。

### 1.9 `thread` — 历史、状态与控制

省略 `T` 时读取当前执行树的公开根；显式目标必须是可见的公开分支，不接受内部子 Agent 分支。分支列表的主体是**会话**。

| 命令 | 行为 |
| --- | --- |
| `thread branch list [S]` | 列当前或指定可见会话的公开分支。 |
| `thread branch show [T]` | 返回 `threadId`、`sessionId`、`name`、`headEntryId`、`version`。 |
| `thread execution show [T]` | 读取执行状态（`RUNNING`、`WAITING`、`EXIT_PENDING` 或 `IDLE`）、更新时间及有权查看的 `activeControlId`、`agent`、`waiting`。 |
| `thread history list [T] [--from ENTRY] [--around ENTRY] [--limit N] [--detail]` | 默认查最近可见消息，页内从旧到新。`--from` 向前翻页、`--around` 查锚点附近，两者互斥；锚点须在当前可见历史中。摘要最多 160 字符，`--detail` 常规最多 2048 字符，窗口大时可进一步缩短。 |
| `thread history search QUERY [--in SCOPE] [--from ENTRY] [--limit N]` | 按消息文本搜索，查询最多 1024 UTF-8 字节。缺省当前公开分支；`SCOPE` 可为公开分支、会话、文件夹（含子树）ID 或 `topics`（本空间目录）。明确指定不可见目标时不回退到更广范围。 |
| `thread history export [T]` | 固定单个公开分支的历史，复核执行和可见性，发布 `thread-<threadId>-history.md` 到来源执行的受管 Temp，返回 `{path}`（宿主绝对路径）。 |
| `thread agent list [T]` / `thread model list [T]` | 列 Agent 或 Builtin 模型候选，检查 `truncated`、`selectionUnavailableReason`，模型列表还可给出 `localModelCatalogUnavailableReason`。 |
| `thread agent show [T]` / `thread model show [T]` | 分别读选中的 Agent ID、名称、驱动，或模型名、变体和执行设置。 |
| `thread job list [T]` | 查询可见作业及当前控制。 |
| `thread interaction list [T] [--cursor CURSOR]` | 列出可代办的待审批和待回答交互，每页最多 100 项。`hasMore` 为真时，把返回的 `nextCursor` 原样作为同一分支下次查询的 `--cursor`；末页不返回 `nextCursor`。每页重新核对资格。 |

历史和搜索返回 `{items,nextFrom,omitted}`，续页使用 `nextFrom`，不是自行选页末（历史页显示顺序和翻页方向相反）。最多 32 KiB，`BYTE_LIMIT` 表示按响应体积截页；范围过大或历史扫描超限返回 `SCAN_LIMIT`，应缩小查询范围。搜索最多覆盖 128 个候选分支；目录范围还受文件夹和会话个数限制。

| 命令 | 修改分支、中止工作或代办交互 |
| --- | --- |
| `thread branch rename T --name NAME --expect-name OLD` | 按当前空间和原分支名称校验。 |
| `thread branch delete T [--confirmation UUID]` | 当前空间 Owner 操作，锁内复核名称、是否最后公开分支和活动工作；最后一条连同会话删除。首个分支无特殊保护，不删除其他公开分支或独立派生历史。停用并清除相关任务目标引用；回收受管目录，不删除 `EXISTING` 文件。 |
| `thread history compact T --head ENTRY` | 对空闲分支按匹配的历史头请求压缩，须允许手动压缩，可能调用模型。 |
| `thread execution abandon T --execution X --expect-version V` | 对匹配的待确认退出执行停止等待；不代表执行进程已退出。 |
| `thread job cancel T --control C --job J` | 仅向匹配的目标控制和 Job 请求取消，不等于进程已退出。 |
| `thread interaction approve T --interaction I [--key K]` / `thread interaction deny T --interaction I [--key K]` | 批准或拒绝适用的工具审批。 |
| `thread interaction answer T --interaction I --answers JSON [--key K]` / `thread interaction decline T --interaction I [--key K]` | 回答或拒答问卷。JSON 仅包含 `answers`：Builtin 用按问题顺序排列的字符串二维数组，Local 用以问题 ID 为键的对象，值按题目规则提供 `text`（字符串）或 `selected`（选择项数组）。 |

交互代办要求来源与目标属于同一个实际用户、不同 Agent 且不同控制，禁止自批、自答；不能凭看得到会话去处理其他用户的交互。重放仍核对目标、交互状态和请求键。结果中的决定或命令状态不等同于工具已经成功执行。

### 1.10 `user schedule` — 个人定时任务

| 命令 | 行为 |
| --- | --- |
| `user schedule list [--from ID] [--limit N]` | 跨空间列本人任务，返回 `items` 和可选 `nextFrom`。 |
| `user schedule show ID` | 查看定时任务设置和当前版本。 |
| `user schedule create` | 按下述参数创建，默认 `--enabled true`。同键重放必须是同一创建请求。 |
| `user schedule edit ID --expect-version V` | 至少修改一个字段；不传目标参数则保留目标。 |
| `user schedule enable ID --expect-version V` / `user schedule disable ID --expect-version V` | 按预期版本启用或停用。 |
| `user schedule delete ID --expect-version V [--confirmation UUID]` | 按预期版本删除，版本冲突时读回设置，不用新版本盲试。 |
| `user schedule run ID --key K` | 手动运行，必须显式传请求键。回执不是 Agent 回复。 |
| `user schedule history ID [--from ID] [--limit N]` | 查询运行记录，按 `nextFrom` 向更早记录翻页。 |

`create` 必传 `--title TITLE`、`--message MESSAGE`、`--agent A`、`--trigger JSON`、`--time-zone TZ` 和下表的一组目标参数。另可传 `--enabled true` 或 `--enabled false`，以及 `[--key K]`。`edit` 在 ID 和版本后只传上述创建必填项中需要修改的字段，改目标时整组替换；启停单独用 `enable` / `disable`。

| 目标参数（只选一组） | 约束 |
| --- | --- |
| `--target CONTINUE --thread T` | 在允许继续的公开分支执行，不传空间、父级、环境和工作区参数。 |
| `--target BRANCH --thread T` | 从允许分叉的公开分支派生，同样不传空间、父级、环境和工作区参数。 |
| `--target NEW_SESSION --environment E --workspace-mode MODE [--space P] [--parent PARENT] [--cwd PATH]` | 禁止 `--thread`，默认当前空间、父级 `root`；`MANAGED` 禁传目录，`EXISTING` 必传已有绝对目录。 |

定时任务属于创建者，空间 Owner 不代管其他用户任务。可选有权访问的协作目标，但 Agent 和环境（包括目标分支环境）须为本人所有。失权停用；目标删除后不回退根目录。标题去除首尾空白后至多 256 个 UTF-16 代码单元，不含控制字符，消息不得空白。重放已删除任务的创建键返回 `SCHEDULE_DELETED`，不会恢复任务。

`--time-zone` 是服务端可识别的区域时区（如 `Asia/Shanghai`）。`--trigger` 是 JSON 对象：

| `type` | `frequency` | 其他必填字段 |
| --- | --- | --- |
| `ONCE` | 不传 | `localDate`（如 `2030-01-31`）、`time`（`HH:mm`） |
| `REPEAT` | `HOURLY` | `minute`（0–59） |
| `REPEAT` | `DAILY` / `WEEKDAYS` | `time` |
| `REPEAT` | `WEEKLY` | `time`、`weekday`（如 `MONDAY`） |
| `REPEAT` | `CRON` | `cron`（不含秒的五字段表达式） |

例如每周一 09:00 的参数可写成 `--time-zone Asia/Shanghai --trigger '{"type":"REPEAT","frequency":"WEEKLY","weekday":"MONDAY","time":"09:00"}'`（按 POSIX Shell 引用）。不要传与触发类型无关的字段。可选 `catchUpMinutes` 为 0–1440，缺省 10，`0` 不补跑早于当前分钟的触发。夏令时缺失的本地分钟跳过，重复分钟只取较早的时刻。有需要计算下一次触发但已无有效时刻时，请调整触发条件。

## 二、宿主机守护与运维命令簇

在宿主机服务账号终端执行 `kk-cli daemon check CARD`，用下方选择器替换 `CARD`。成功无输出只说明本地文件通过校验；到 Web 确认卡片为 `READY`。需要前台启动时，先停止该卡片的受管服务，再运行 `kk-cli daemon start CARD`，避免争用运行锁。

恢复异常视图的草稿备份不使用 CLI。保持原环境 `READY`，用原账号在 Web 的 IDE 环境列表选择该环境的**恢复备份**，无需重开原视图。

### 2.1 `daemon` — 卡片绑定、检查与常驻启动

| 命令 | 行为 |
| --- | --- |
| `daemon bind --studio ORIGIN --env DEPLOYMENT_UUID.ENVIRONMENT_ID [--card-root ABS_PATH]` | 从 stdin 读取一行一次性绑定码（最多 4 KiB，交互终端关闭回显）。只接受受信 HTTPS 或回环 HTTP，不跟随重定向，兑换超时 20 秒。校验返回的卡片归属并写入 `daemon.json` 和 `daemon.token`（POSIX 私有目录 `0700`，文件 `0600`）；成功显示 `Environment card bound.`。不能替换正在运行的卡片。 |
| `daemon start CARD [--card-root ABS_PATH] [--runtime-dir ABS_PATH]` | 以 `daemon.lock` 独占打开卡片，启动本机 IPC 和注册。`--runtime-dir` 为程序发行目录，不是状态目录；默认取可执行文件所在目录。服务端明确拒绝注册时输出停止说明并以 `0` 退出，先按诊断重绑或升级再启动，不让服务管理器无限重启。 |
| `daemon check CARD [--card-root ABS_PATH]` | 离线校验卡片元数据、凭据文件与基础配置缓存，不发网络请求、不修改卡片，成功无输出。 |
| `--version` | 输出 `kk-cli <version>`。 |

`CARD` 首选完整 `DEPLOYMENT_UUID.ENVIRONMENT_ID`；也接受能唯一定位的精确卡片名或单独数字环境 ID。跨部署重名或重号时须用完整选择器；`bind --env` 始终须用完整选择器。默认卡片根为 `~/.kk-studio/environments/`，`--card-root` 必须是绝对路径且不能是文件系统根，目录及直接父目录都须对当前用户私有。安装、更新、绑定和卸载使用同一根目录的 `install.lock`；官方安装器已持锁时用内部 `--install-lock-held`，仍须独立检查卡片的运行锁。

## 三、内部辅助命令簇

这些命令由入口单独分派，不出现在帮助中，不是 Agent 或宿主用户的交互接口。

| 命令 | 职责与退出码 |
| --- | --- |
| `install-lock hold ABS_DIR` | 官方安装器独占 `<ABS_DIR>/install.lock`，打印 `locked`，读至 stdin EOF 后释放。忙为 `75`，参数错误 `2`，读写或加解锁失败 `77`。 |
| `install-lock wait ABS_DIR SEC` | 等待 `<ABS_DIR>/daemon.lock` 释放，`SEC` 可为 0–3600 秒，超时 `76`，参数错误 `2`，I/O 失败 `77`。 |
| `__native-helper ABS_STATE_DIR` | 使用父进程建立的私有状态目录隔离和回收受管子进程树，并向 Daemon 提交进程退出证据。 |
| `__login-environment NONCE` | 在非交互登录 Bash 中采样环境，按 nonce 定界输出；采样端 stdout 最多 4 MiB、stderr 最多 1 MiB，过滤 `PWD`、`OLDPWD`、`SHLVL`、`_`、`KK_STUDIO_PROCESS_SCOPE`。 |

## 参考文档

- [Daemon IPC 规格](spec.md#授权调用与恢复)：本机 HTTP 接口、状态码和调用恢复。
- [Go 命令入口](../../environment/cmd/kk-cli/main.go)：参数分派、运行入口和输出规则。
- [本地命令与帮助](../../environment/cmd/kk-cli/cli_arguments.go)：宿主机和本地工具参数、帮助生成与默认值。
- [服务端命令语法](../../environment/internal/executionipc/studio_operations.go)：操作名、公开路径和参数定义。
- [权限与协议校验](../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java)：逐操作权限和参数约束。
- [本人确认](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/CliConfirmations.java)：申请、核对、签发和事务消费。
- [固定材料](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/WorkspaceMergeMaterials.java)：清单字段、快照限额和缺失原因。
- [命令与帮助测试](../../environment/cmd/kk-cli/delegate_cli_test.go)：核对派发参数、回执和分层帮助。
- [诊断回归测试](../../environment/cmd/kk-cli/cli_failure_ipc_test.go)：检查编译后程序的失败输出与退出码。

---

上级：[Environment](README.md) · [系统设计](../system-design.md)
