# kk-cli 命令参考

`kk-cli` 是 Environment Daemon 的 Go 可执行文件（源码入口 [`environment/cmd/kk-cli/main.go`](../../environment/cmd/kk-cli/main.go)），随每张 Environment 卡片安装于 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。

在主机终端绑定或离线检查卡片，直接查第二节「宿主机守护与运维命令簇」。第一节的 `space`、`session`、`env`、`mcp`、`plugin` 和 `lsp` 需要 Daemon 给子进程注入的短期 IPC 句柄，普通终端没有这个句柄。第三节仅供官方安装脚本、Daemon 或 LSP 管理命令内部调用。

## 命令树总览

不带参数或传 `--help` / `-h` 打印顶层用法。`daemon` 和六个执行期命令组单独输入时列出子命令，子命令后仅传帮助选项时打印用法，无需执行句柄。除下文单列的工具错误、远程退出和内部命令外，这些命令成功退出 `0`，失败向 stderr 写入 `kk-cli:` 开头的诊断并退出 `1`。

```text
kk-cli
├── 1. Agent 执行期命令簇（仅活跃回合内有效，经本机 Execution IPC 鉴权）
│   ├── space
│   │   └── inspect [--cursor <cursor>]                  # 分页查看当前空间的分组、会话与公开分支
│   ├── agent
│   │   ├── list [--cursor <cursor>]                     # 查看可用 Agent
│   │   └── inspect <agent-id>                           # 查看可共享的 Agent 信息
│   ├── thread
│   │   ├── branch / send / wait / stop                  # 派发和跟踪公开分支上的工作
│   │   └── status [--thread <id>]                       # 查看公开分支当前状态
│   ├── workspace
│   │   ├── inspect --thread <uuid>                      # 检查分支目录与文件版本
│   │   ├── checkpoint --thread <uuid> --entry <uuid>    # 查询回合结束时的文件版本
│   │   └── diff --thread <uuid> --from <uuid> --to <uuid>
│   ├── session
│   │   ├── create                                      # 在当前空间创建会话并发送首条消息
│   │   ├── history [--thread <id>] [--cursor <cursor>]  # 分页读取当前或同空间可见 Thread 的消息历史（JSON）
│   │   └── export [<session-id>]                        # 将会话全部可见用户分支导出为 Markdown 到受管 Temp
│   ├── env
│   │   ├── list                                         # 列出本空间当前可用 Environment 及在线状态
│   │   ├── cp --from <env> --to <env> <src> <dst>       # 在两个不同 Environment 之间经端到端通道复制文件
│   │   └── exec --env <env> --workdir <dir> -- <cmd...> # 在目标 Environment 远程执行命令并实时转发输出与退出码
│   ├── mcp
│   │   ├── list [<server>] [--all-parameters]           # 列出宿主已启用 MCP 服务的工具签名与参数说明
│   │   └── call <server>.<tool> [args...]               # 调用本机宿主 MCP 工具（由 Daemon 直接执行）
│   ├── plugin
│   │   ├── list [<plugin>] [--all-parameters]           # 列出当前执行 Actor 可用的 Studio 插件工具清单
│   │   └── call <plugin>.<tool> [args...]               # 调用 Studio 侧插件工具（支持文件流式上传与产物回传）
│   └── lsp
│       ├── goto-definition <path> <line> [<character>] # 查找定义
│       ├── workspace-symbols <path> <query> [<limit>]   # 查找工作区符号
│       └── java-decompile <path> <target>               # 通过 JDTLS 查看 Java 类
│
├── 2. 宿主机守护与运维命令簇（宿主机直接调用或由 OS 服务托管）
│   ├── daemon
│   │   ├── bind --studio <origin> --env <uuid> [--card-root <dir>]
│   │   │                                                # 从 stdin 读一次性绑定码并兑换注册凭据写入本地卡片
│   │   ├── start <name|uuid> [--card-root <dir>] [--runtime-dir <dir>]
│   │   │                                                # 持 daemon.lock 启动常驻 Daemon 并接管本机能力与 IDE
│   │   └── check <name|uuid> [--card-root <dir>]        # 离线校验卡片元数据、凭据与基础配置完整性
│   ├── ide-recovery
│   │   ├── list --data-dir <dir>                        # 列出托管 IDE 草稿恢复备份摘要（含 .prior，不回显正文）
│   │   ├── export <viewId>[.prior] <out.json> --data-dir <dir>
│   │   │                                                # 独占 0600 导出恢复记录到目录外路径（Linux/macOS）
│   │   └── archive <viewId>[.prior] <out.json> --data-dir <dir>
│   │                                                    # 离线持 daemon.lock 落盘归档并移除源记录（Linux/macOS）
│   ├── --lsp-profiles                                   # 列出内置支持的语言服务器 Profile（当前为 typescript-language-server-4.3.4_typescript-5.8.3）
│   ├── --install-lsp <profile> <dir>                    # 在指定绝对目录安装语言服务器运行库
│   ├── --lsp-config <profile> <dir>                     # 输出可直接粘贴到环境卡片的 LSP JSON 配置片段
│   ├── --help, -h                                       # 打印顶层、命令组或子命令的用法
│   └── --version                                        # 打印当前 kk-cli 发行版本号
│
└── 3. 内部辅助命令簇（供安装脚本、Daemon 或 LSP 管理命令内部调用，非交互接口）
    ├── install-lock hold <dir> | wait <dir> <sec>       # 官方安装脚本使用的跨平台目录锁与运行锁等待辅助
    ├── __native-helper <abs-state-dir>                  # 原生进程监管器拉起的 POSIX / Windows 进程树隔离与回收器
    └── __login-environment <nonce>                      # 在非交互登录 Bash 中采样宿主环境变量并按 nonce 定界输出
```

```mermaid
---
title: 命令路由
---
flowchart TD
  subgraph Exec["Agent 执行期"]
    CLI1["space · session · env<br>mcp · plugin · lsp"]
  end

  subgraph Daemon["宿主 Daemon"]
    IPC["Execution IPC"]
    Local["宿主 MCP · LSP"]
    E2E["file / exec 对等流"]
  end

  subgraph Studio["Studio 服务端"]
    API["ExecutionOperations"]
  end

  subgraph Host["宿主机运维"]
    CLI2["daemon · ide-recovery<br>--lsp-*"]
    Disk["卡片 · 恢复目录 · LSP"]
  end

  CLI1 -- "Bearer" --> IPC
  IPC -- "mcp.* / lsp.*" --> Local
  IPC -- "直连 / 中继" --> E2E
  IPC -- "转发" --> API
  CLI2 --> Disk
```

---

## 一、Agent 执行期命令簇

Builtin `shell` 工具与 Local Agent 回合共用这套命令面。Daemon 在拉起子进程前会在内存中签发随机 256 位句柄并注入环境变量，在 Bash 登录初始化后将 `kk-cli` 所在目录置于 `PATH` 首位：

- **鉴权与作用域**：常规命令向 `KK_IPC_ADDR` 指定的回环地址发送 `POST /v1/call`（`env exec` 走 `POST /v1/exec` 流式通道），以 `KK_EXECUTION_HANDLE` 作为 Bearer。句柄绑定当前执行 ID、控制目标 ID 与冻结的分支 `cwd`，不限定具体操作：本机操作取决于对应能力是否启用，转发给 Studio 的操作由 Studio 逐次复核。**所属执行结束、取消、超时或本机撤销句柄后，句柄失效**，且不随 Daemon 重启恢复。
- **二次复核与不重放**：`mcp` 与 `lsp` 由本机 Daemon 执行。`space`、`agent`、`thread`、`workspace`、`session`、`env` 与 `plugin` 涉及的 Studio 请求走当前 `READY` 连接的 `capabilities` 流（不转发本机 Bearer）；Studio 独立复核执行状态与当前成员和资产权限。连接中断导致结果未知时绝不自动重放。

### 1.1 `space` — 查看当前协作空间目录

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli space inspect [--cursor <cursor>]` | 分页（每页 100 条）只读查看当前会话所在 ChatSpace 的目录元数据，后端实现见 [`ChatSpaceInspect`](../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceInspect.java)。 |

- **返回结构**：JSON 包含 `space`（`{id, title}`）、当前冻结的 `environmentId` 与 `cwd`、`parentId`、`entries` 与 `nextCursor`。
- **资源排序与钻取**：
  - 目录视图按 `GROUP → SESSION` 顺序返回（各 `Entry` 含 `kind`、`id`、`title`、`position` 与 `childrenCursor`）。
  - `GROUP` 与 `SESSION` 带 `childrenCursor`：传入 `--cursor <childrenCursor>` 可进入子分组，或查看目标 `SESSION` 下的公开分支（`kind = "THREAD"`）。分支条目的 `position` 与 `childrenCursor` 均为 `null`。
- **游标与防越权**：游标格式为 `<spaceId>:<scope>:<parentId>:<afterKind>:<afterId>`（空位用 `-`），长度不超过 128 字符。游标只是分页偏移，不能访问当前空间之外的资源。

### 1.2 `agent` 与 `thread` — 发现可用 Agent 和查看进度

| 命令 | 结果 |
| --- | --- |
| `kk-cli agent list [--cursor <cursor>]` | `items` 每页至多 100 个，合并本人和当前空间共享的可用 Agent，按 UUID 排序。不可见项可能使当前页不足 100 个；继续使用 `nextCursor`，直到它为空 |
| `kk-cli agent inspect <agent-id>` | 查看单个可用 Agent 的 ID、所有者、名称、说明、驱动及绑定环境和运行时信息，不返回提示词、凭据或工具授权 |
| `kk-cli thread status [--thread <id>]` | 默认查看当前执行树的公开根。指定 ID 时只允许当前空间内可见的公开 Thread。返回所属会话、名称、历史头、版本、更新时间、活动控制目标 `activeControlId`（无目标时为空）和 `RUNNING`、`WAITING`、`EXIT_PENDING` 或 `IDLE` 状态 |

列表游标只用于同一空间内翻页。能读取其他会话的状态，不代表可以向其中写入或停止任务。

### 1.3 `session` — 读取与导出会话历史

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli session history [--thread <id>] [--cursor <cursor>]` | 按页（每页 100 条）读取目标用户 `Thread` 的完整可见消息路径。实现见 [`ExecutionSessionHistoryOperation`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ExecutionSessionHistoryOperation.java)。 |
| `kk-cli session export [<session-id>]` | 将目标 `Session` 内所有可见用户分支的当前快照渲染为 Markdown 文件写入受管 Temp。实现见 [`ExecutionSessionExportOperation`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ExecutionSessionExportOperation.java)。 |

- **`session history` 参数与输出**：
  - `--thread <uuid>` 缺省为当前执行所属的根 `Thread`；也可传入同空间内其他可见用户 `Thread` 的规范 UUID。
  - `--cursor <entryId>` 为上一页最后一条 `Entry` 的 UUID；若该条目已不在目标分支当前路径中，返回参数错误。末页 `nextCursor` 为 `null`。返回 `{threadId, items, nextCursor}`，`items` 为标准 `HarnessSessionEntryDTO` 列表。
- **`session export` 参数与输出**：
  - `<session-id>` 缺省为当前 `Session`；指定同空间其他可见 `Session` UUID 时按同一权限复核。
  - 文件以 `session-<sessionId>-history.md` 原子发布到冻结会话工作区的受管 Temp 目录（`<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`），stdout 返回 `{"path":"<宿主绝对路径>"}`，供 Agent 按需用 `read` 或 `grep` 分段检索。

### 1.4 `env` — 跨环境发现、文件复制与远程命令执行

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli env list` | 列出当前空间内该执行 Actor 可用（自有 + 共享）且未删除的 Environment 清单，输出 `{"environments":[{"id","name","ownerId","online"}]}`，不暴露任何配置或凭据。 |
| `kk-cli env cp --from <env> --to <env> <src> <dst>` | 在两个不同 Environment UUID 之间复制单个文件（`--from` 与 `--to` 须为不同规范 UUID）。实现见 [`env_copy.go`](../../environment/cmd/kk-cli/env_copy.go)。 |
| `kk-cli env exec --env <env> --workdir <dir> -- <cmd...>` | 在目标 Environment 指定的绝对 `workdir` 下执行外部命令，实时转发 `stdout` / `stderr`，并按下方退出语义退出。实现见 [`env_exec_cli.go`](../../environment/cmd/kk-cli/env_exec_cli.go)。 |

- **`env cp` 传输与原子性**：
  - 两端都须就绪。`src` 和 `dst` 分别按各自主机系统填写绝对路径。源须为普通文件，末段不能是符号链接。目标父目录须已存在且支持硬链接。Daemon 在目标目录暂存并校验长度、SHA-256 和发布授权后用硬链接发布，目标已存在时返回 `DESTINATION_EXISTS`，不覆盖。
  - Studio 校验源和目标的权限并签发端到端授权。Daemon 可复用已有对等连接；新建连接时先走中继，条件允许时再尝试 P2P。源与目标之一为本机时走本地读取或本地原子发布（`publish-local`）。
  - 成功时向 stdout 输出 `{"operationId":"<uuid>","status":"COMPLETE"}` 并返回退出码 `0`；非 `COMPLETE`（如 `FAILED`、`UNKNOWN`）时向 stderr 输出含 `operationId` 与状态的错误文本并以 `1` 退出。
- **`env exec` 退出语义**：
  - `--env` 为另一张已就绪且当前执行者有权使用的环境卡片 UUID，指定当前环境会被拒绝。工作目录和参数不能含 NUL。序列化后的 `ExecOpen` 最多 8 KiB。源端每 2 秒发送心跳，目标端租约 5 秒，执行最长 24 小时。
  - `--` 之后为完整 `argv`（不允许空命令），远端子进程从空 stdin 读取，CLI 不转发自己的 stdin。目标端返回 0–255 的退出码时 CLI 以该数值退出；非 Windows 上大于 255 的退出码输出 `remote command exited with status <code>` 并以 `1` 退出（Windows 原样传出）。远端未启动（`ExecNotStarted`，如 `TARGET_CHANGED` 拒绝或未发出 OPEN 的连接失败）、被终止无退出码或结果未知（`ExecUnknown`）时，CLI 输出带 `operationId` 的诊断并以 `1` 退出。执行请求发出后连接异常时，Daemon 不重发命令，只在最多 20 秒内查询操作状态，仍无法确认时按状态未知处理。

### 1.5 `mcp` 与 `plugin` — 工具发现与调用

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli mcp list [<server>] [--all-parameters]` | 列出宿主已启用 MCP 服务的工具（可按服务 ID 筛选）。 |
| `kk-cli mcp call <server>.<tool> [args...]` | 调用宿主机本地配置的 MCP 工具（在 Daemon 进程内执行，Studio 仅作准入授权）。 |
| `kk-cli plugin list [<plugin>] [--all-parameters]` | 列出当前执行 Actor 租约内可用的 Studio 插件工具（可按插件名筛选）。 |
| `kk-cli plugin call <plugin>.<tool> [args...]` | 经 Studio 转发执行插件工具，支持二进制文件参数签名直传与下载产物自动落盘。 |

两类工具命令共用 [`environment/internal/toolcli`](../../environment/internal/toolcli/args.go) 的统一参数解析与渲染规则：

- **列表展示**：按服务/插件名与工具名排序，以 TypeScript 风格输出签名与说明；可选参数超过 2 个时默认折叠，传 `--all-parameters` 展开全部参数；该选项只能出现一次，最多指定一个目标过滤条件。
- **调用标识符**：`<target>.<tool>` 按最长匹配前缀识别包含点号的服务/插件 ID。
- **参数形式（二选一）**：
  - 键值形式：`key=value`、`--key value`、`--key=value`。传 `--key @path` 读取本地路径：`mcp` 按有界 ≤ 1 MiB UTF-8 文本读入，`plugin` 按目标参数 Schema 自动区分文本读取或对文件参数经 Studio 签名 PUT 流式直传，并改写为操作级 `resource://files/<id>` 引用。插件文件参数最多 32 个，总量不超过受管 Temp 的 2 GiB 配额。
  - 整体 JSON 形式：`--args '<json-object>'` 或 `--args -`（从 stdin 读入 ≤ 1 MiB UTF-8 JSON 对象）；使用 `--args` 时不得混用其他键值参数。
- **输出与错误格式**：
  - 短文本直接打印至 stdout；内联图片/音频/二进制、超过 64 KiB 的文本及插件下载物原子落盘到 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/` 并输出绝对路径。
  - 工具调用失败与参数错误统一输出结构化 JSON `{"target":"...","tool":"...","issue":"..."}` 至 stdout 并以退出码 `1` 退出。`issue` 是工具或 Studio 给出的失败说明（工具正文为空时为 `tool execution failed`，调用发出后断连无法确认结果时为 `tool result is unknown; call was not retried`）；失败结果中超过 64 KiB 的文本与二进制同样写入 Temp 并输出绝对路径。

### 1.6 `lsp` — 定义、工作区符号与 Java 类

| 命令 | 参数与结果 |
| --- | --- |
| `kk-cli lsp goto-definition <path> <line> [<character>]` | 行和字符均从 1 开始；字符按 Unicode 码点计数，默认 1。Daemon 按与语言服务器协商的位置编码转换。逐行返回定义的位置，有行列时格式为 `路径或 URI:行:列`；未找到时输出 `No results found`。 |
| `kk-cli lsp workspace-symbols <path> <query> [<limit>]` | 用文件定位工作区并搜索符号。`query` 不能为空白；含空格时作为一个 Shell 参数传入。`limit` 为 0–500 的整数，默认 50。每行格式为 `名称 (种类) - URI`；0 或无结果时输出 `No symbols found`。 |
| `kk-cli lsp java-decompile <path> <target>` | `path` 须属于配置了 JDTLS 的工作区。`target` 可以是 `jdt://` URI、包含该 URI 的查询结果行、`file://` URI 或本机类文件路径。含空格的 URI 或结果行须作为一个参数传入。返回类的文本内容。 |

- **本机路径**：`path` 是当前 Daemon 主机上工作区内的现有文件，用于选择语言服务器和项目根。CLI 按自身进程的工作目录将相对 `path` 和本机文件形式的 `target` 转为绝对路径；URI 和包含 `jdt://` URI 的结果行保留原样。路径不是相对浏览器或 Studio Server 解析，也不以 `path` 的父目录解析 `target`。
- **调用与授权**：Builtin 通过 `shell` 调用，Local Agent 使用本次运行已有的执行句柄。Daemon 校验执行仍活跃且 `lsp` 能力已启用；与 Studio 断连期间不接受新查询，已开始的查询照常完成。查询只在该 Daemon 上执行，不经 Studio RPC，不能指定其他环境。每项查询内部限时 180 秒，受所属执行和调用方的较短时限及取消约束；例如 Builtin 前台 `shell` 默认只有 120 秒。
- **IPC 与退出**：操作分别为 `lsp.goto-definition`、`lsp.workspace-symbols`、`lsp.java-decompile`；`Request.Args` 仅按顺序携带位置参数，不含组名或子命令；Daemon 校验数量和值。成功向 stdout 输出文本；参数无效、无可用语言服务、授权失效或结果放入 IPC 响应后超过 4 MiB 时，以非零状态退出并给出诊断，不泄漏底层敏感错误，也不静默截断结果。

---

### 1.7 `workspace` — 核对分支文件版本

指定同空间可见的公开分支，调用者还须有权使用对应环境。以下历史位置均为该分支路径上的 `TURN_END` Entry ID，不是 Git 提交 ID，也不是执行控制标识。

| 命令 | 结果 |
| --- | --- |
| `kk-cli workspace inspect --thread <uuid>` | 目录方式、实际工作路径，以及当前提交或不可用原因 |
| `kk-cli workspace checkpoint --thread <uuid> --entry <uuid>` | 对应的文件提交或缺失原因。已有目录不会产生托管版本 |
| `kk-cli workspace diff --thread <uuid> --from <uuid> --to <uuid>` | 从起始位置到结束位置的文件变化。任一版本不可用时不以当前文件代替 |

### 1.8 跨会话派发与跟踪

仅 Agent 所有者本人使用已显式开启委派的 Agent 时，可从当前公开分支向同空间的其他公开分支派发。每个来源控制目标最多派发 8 条命令，同时最多占用 4 个目标控制。被派发的控制目标不能继续派发。停止来源不会级联停止已经接纳的公开工作。

| 命令（均以 `kk-cli` 开头） | 行为 |
| --- | --- |
| `session create --key K --agent A --environment E --title T --message M --workspace-mode MODE` | `MANAGED` 禁止传目录，`EXISTING` 必须加 `--cwd` 和宿主绝对路径 |
| `thread branch --key K --thread B --agent A --title T --message M` | 另加 `--head H` 或 `--entry H`。历史文件版本缺失时不能替用户选择当前文件 |
| `thread send --key K --thread B --message M` | 另加 `--head H --agent A` 开始新工作，或 `--control C` 追加消息 |
| `thread wait --thread B --sequence N` | 查询本人本次派发的命令，`--timeout` 为 0 至 15 秒，默认 10 秒。`APPLIED` 仅表示命令已应用，结果另查分支状态和历史 |
| `thread stop --key K --thread B --control C` | 只能停止当前来源控制亲自启动的目标控制；追加消息不授予停止权 |

`K` 是幂等键；`A`、`E`、`B`、`H`、`C` 分别为 Agent、环境、分支、历史位置和控制目标的 UUID。`T` 是标题，`M` 是消息。创建、分叉和发送成功时返回 `sessionId`、`threadId`、`commandSequence`、`controlId` 和 `key`。用其中的 `commandSequence` 作为 `N`。重试须使用原键和原参数。

## 二、宿主机守护与运维命令簇

本组命令无需活跃 Agent 回合，直接操作本机卡片目录、IDE 恢复存储或语言服务器库。

### 2.1 `daemon` — 卡片绑定、检查与常驻启动

| 命令 | 关键参数与行为 |
| --- | --- |
| `kk-cli daemon bind --studio <origin> --env <uuid> [--card-root <dir>]` | 从 stdin 读取一行非空一次性绑定码，最多 4 KiB（交互终端自动关闭回显），向 `<origin>/api/daemon/bind` 兑换凭据；仅接受受信 HTTPS 或回环 HTTP 且不跟随重定向，HTTP 请求超时 20 秒。成功写入 `daemon.json` 与 `daemon.token`（POSIX 目录 `0700`，两个文件均为 `0600`），并输出 `Environment card bound.`。拒绝覆盖正在运行的卡片（检查 `daemon.lock`）。 |
| `kk-cli daemon start <name\|uuid> [--card-root <dir>] [--runtime-dir <dir>]` | 按规范 UUID 或精确名称选择卡片（重名须用 UUID；可选参数跟在选择器后，`--runtime-dir` 必须为绝对路径）。独占取得 `daemon.lock`、启动本机 Execution IPC 并注册到 Studio。若 Studio 明确拒绝注册（如卡片失效或协议版本不兼容），向 stderr 输出停止说明并以 **`0`** 正常退出，阻止 systemd / launchd 无限重启。 |
| `kk-cli daemon check <name\|uuid> [--card-root <dir>]` | 离线检查卡片元数据与凭据，并读取本地基础配置缓存，不修改卡片文件、不发起网络连接，成功时 stdout 无输出。 |

- **默认卡片根与锁策略**：卡片根目录默认为 `~/.kk-studio/environments/`，每张卡片使用其下的 `<uuid>/`。可用 `--card-root <绝对路径>` 覆盖根目录（不能是文件系统根，目录及直接父目录须对当前用户私有）。同一根目录下各卡片的安装、更新、绑定与卸载由单一外层锁 `<card-root>/install.lock` 串行保护（官方安装器已持锁时，调用 `daemon bind` 传入内部标志 `--install-lock-held` 以复用外层锁，运行锁 `daemon.lock` 仍独立检查）。

### 2.2 `ide-recovery` — 本地 IDE 草稿恢复

实现位于 [`ide_recovery_cli.go`](../../environment/cmd/kk-cli/ide_recovery_cli.go)。仅读取 `--data-dir <绝对路径>` 下的持久化恢复记录（`<data-dir>/ide/recovery/`），**绝不加载卡片配置或凭据**，也不跟随符号链接、FIFO 或超过 16 MiB 配额的异常文件。

| 命令 | 平台支持与行为 |
| --- | --- |
| `kk-cli ide-recovery list --data-dir <dir>` | 输出 JSON `{"backups":[...]}`，每项都有 `viewId`。仅上一版本 `.prior` 输出 `prior: true`；目录项为普通文件且能读取其元数据时才输出 `bytes`。成功读取记录且时间戳有效时输出 `createdAt` 和 `complete`；读取出错或时间戳无效时输出 `problem`。永不输出草稿正文或文档路径。 |
| `kk-cli ide-recovery export <viewId>[.prior] <out.json> --data-dir <dir>` | 仅 Linux/macOS。独占（`O_EXCL`）以 `0600` 权限将校验通过的恢复 JSON 写出到恢复目录之外的新绝对路径，保留源记录；成功后 stdout 输出 `Exported IDE recovery` 摘要。 |
| `kk-cli ide-recovery archive <viewId>[.prior] <out.json> --data-dir <dir>` | 仅 Linux/macOS。先获取 `daemon.lock`（Daemon 运行中返回忙错误），落盘 `fsync` 输出文件与目标目录后，再删除源记录并同步恢复目录；成功后 stdout 输出 `Archived IDE recovery` 摘要。 |

### 2.3 LSP 管理与版本查询

实现位于 [`lsp_cli.go`](../../environment/cmd/kk-cli/lsp_cli.go)。

| 命令 | 说明 |
| --- | --- |
| `kk-cli --lsp-profiles` | 打印内置支持的语言服务器 Profile 列表（当前提供 `typescript-language-server-4.3.4_typescript-5.8.3`，仅 Linux/amd64；安装需要 `npm`，运行需要 Node.js 18 或更高版本）。 |
| `kk-cli --install-lsp <profile> <absolute-dir>` | 采样宿主登录 Bash 环境，将指定 Profile 的语言服务器安装到给定绝对目录，成功后 stdout 输出 `Installed <profile> at <installed-path>`。 |
| `kk-cli --lsp-config <profile> <absolute-dir>` | 校验已安装目录并打印标准 JSON `{"servers":{...}}`（含 `command`、`extensions`、`rootMarkers`、`firstMatchMarkers`），可直接填入 Studio 环境卡片的 LSP 配置。 |
| `kk-cli --version` | 输出 `kk-cli <version>`（对应当前发行版本）。 |

## 三、内部辅助命令簇

以下子命令在 `main.go` 入口最先分派（不出现在 `--help` 中），仅供官方安装脚本、Daemon 运行时或 LSP 管理命令内部调用：

| 内部命令 | 调用方 | 职责与退出码约定 |
| --- | --- | --- |
| `kk-cli install-lock hold <abs-dir>` | `install.sh` / `install.ps1` | 独占获取 `<abs-dir>/install.lock`，向 stdout 打印 `locked` 后阻塞等待 stdin EOF 再释放退出；读取 stdin 出错时先释放锁并向 stderr 报告，与取得、写出或释放锁失败一样退出 **`77`**；锁忙退出 **`75`**，参数错误退出 **`2`**。 |
| `kk-cli install-lock wait <abs-dir> <sec>` | `install.sh` / `install.ps1` | 等待 `<abs-dir>/daemon.lock` 释放（超时 `0–3600` 秒），用于重装或卸载前确认 Daemon 已完全退出；超时退出 **`76`**，I/O 失败退出 **`77`**，参数错误退出 **`2`**。 |
| `kk-cli __native-helper <abs-state-dir>` | [`environment/internal/native`](../../environment/internal/native) | 接收父进程创建的绝对私有状态目录，作为受管子进程（Shell / LocalAgent / 探针）的隔离启动器与进程树回收器：Linux 使用 subreaper，macOS 采样 session 与后代进程，Windows 使用 Job Object，向父 Daemon 报告权威进程退出证据。 |
| `kk-cli __login-environment <nonce>` | Daemon、`--install-lsp`、`--lsp-config`（[`login_environment.go`](../../environment/cmd/kk-cli/login_environment.go)） | 在 `bash -lc` 登录 Shell 中通过 `exec` 启动，将完整环境变量按 `\x00kk-studio-login-env:<nonce>\x00` 定界写入 stdout。采样侧对 stdout（4 MiB）和 stderr（1 MiB）执行有界读取，并过滤临时变量（`PWD`/`OLDPWD`/`SHLVL`/`_`/`KK_STUDIO_PROCESS_SCOPE`）；Daemon 用其解析 LSP、宿主 MCP 与本地 Agent 进程的环境，LSP 管理命令据此安装或生成配置。 |

## 参考文档

- [Daemon 规格契约](spec.md#授权调用与恢复)：本机 IPC 请求、状态码与结果交付规则
- [Mux](../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Environment](README.md) · [系统设计](../system-design.md)
