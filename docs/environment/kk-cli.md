# kk-cli 命令参考

`kk-cli` 是 Environment Daemon 的唯一 Go 可执行文件（源码入口 [`environment/cmd/kk-cli/main.go`](../../environment/cmd/kk-cli/main.go)），随每张 Environment 卡片安装于 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。

在主机终端绑定或离线检查卡片，直接查第二节「宿主机守护与运维命令簇」。第一节的 `space`、`session`、`env`、`mcp` 和 `plugin` 需要 Daemon 给子进程注入的短期 IPC 句柄，普通终端没有这个句柄。第三节仅供官方安装器或 Daemon 自身调用。

## 命令树总览

```text
kk-cli
├── 1. Agent 执行期命令簇（仅活跃回合内有效，经本机 Execution IPC 鉴权）
│   ├── space
│   │   └── inspect [--cursor <cursor>]                  # 分页查看当前空间的分组、会话、画布与公开分支
│   ├── session
│   │   ├── history [--thread <id>] [--cursor <cursor>]  # 分页读取当前或同空间可见 Thread 的消息历史（JSON）
│   │   └── export [<session-id>]                        # 将会话全部可见用户分支导出为 Markdown 到受管 Temp
│   ├── env
│   │   ├── list                                         # 列出本空间当前可用 Environment 及在线状态
│   │   ├── cp --from <env> --to <env> <src> <dst>       # 在两个不同 Environment 之间经端到端通道复制文件
│   │   └── exec --env <env> --workdir <dir> -- <cmd...> # 在目标 Environment 远程执行命令并实时转发输出与退出码
│   ├── mcp
│   │   ├── list [<server>] [--all-parameters]           # 列出宿主已启用 MCP 服务的工具签名与参数说明
│   │   └── call <server>.<tool> [args...]               # 调用本机宿主 MCP 工具（由 Daemon 直接执行）
│   └── plugin
│       ├── list [<plugin>] [--all-parameters]           # 列出当前执行 Actor 可用的 Studio 插件工具清单
│       └── call <plugin>.<tool> [args...]               # 调用 Studio 侧插件工具（支持文件流式上传与产物回传）
│
├── 2. 宿主机守护与运维命令簇（宿主机直接调用或由 OS 服务托管）
│   ├── daemon
│   │   ├── bind --studio <origin> --env <uuid> [--card-root <dir>]
│   │   │                                                # 从 stdin 读一次性绑定码并兑换注册凭据写入本地卡片
│   │   ├── start <name|uuid> [--card-root <dir>] [--runtime-dir <dir>]
│   │   │                                                # 持 daemon.lock 启动常驻 Daemon 并接管本机能力与 IDE
│   │   └── check <name|uuid> [--card-root <dir>]        # 离线校验卡片元数据、凭据与基础配置完整性
│   ├── skills --env <uuid> <action>                      # 管理该卡片的平台技能
│   ├── ide-recovery
│   │   ├── list --data-dir <dir>                        # 列出托管 IDE 草稿恢复备份摘要（含 .prior，不回显正文）
│   │   ├── export <viewId>[.prior] <out.json> --data-dir <dir>
│   │   │                                                # 独占 0600 导出恢复记录到目录外路径（Linux/macOS）
│   │   └── archive <viewId>[.prior] <out.json> --data-dir <dir>
│   │                                                    # 离线持 daemon.lock 落盘归档并移除源记录（Linux/macOS）
│   ├── --lsp-profiles                                   # 列出内置支持的语言服务器 Profile（当前为 typescript-language-server-4.3.4_typescript-5.8.3）
│   ├── --install-lsp <profile> <dir>                    # 在指定绝对目录安装语言服务器运行库
│   ├── --lsp-config <profile> <dir>                     # 输出可直接粘贴到环境卡片的 LSP JSON 配置片段
│   └── --version                                        # 打印当前 kk-cli 发行版本号
│
└── 3. 内部辅助命令簇（供安装脚本、Daemon 或 LSP 管理命令内部调用，非交互接口）
    ├── install-lock hold <dir> | wait <dir> <sec>       # 官方安装脚本使用的跨平台目录锁与运行锁等待辅助
    ├── __native-helper ...                              # 原生进程监管器拉起的 POSIX / Windows 进程树隔离与回收器
    └── __login-environment <nonce>                      # 在非交互登录 Bash 中采样宿主环境变量并按 nonce 定界输出
```

```mermaid
---
title: kk-cli 命令路由
---
flowchart TD
  subgraph Exec["Agent 执行期"]
    CLI1["space · session · env<br>mcp · plugin"]
  end

  subgraph Daemon["宿主 Daemon"]
    IPC["Execution IPC"]
    MCP["宿主 MCP"]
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
  IPC -- "mcp.*" --> MCP
  IPC -- "直连 / 中继" --> E2E
  IPC -- "转发" --> API
  CLI2 --> Disk
```

---

## 一、Agent 执行期命令簇

Builtin `shell` 工具与 Local Agent 回合共用这套命令面。Daemon 在拉起子进程前会在内存中签发随机 256 位句柄并注入环境变量，在 Bash 登录初始化后将 `kk-cli` 所在目录置于 `PATH` 首位：

- **鉴权与作用域**：常规命令向 `KK_IPC_ADDR` 指定的回环地址发送 `POST /v1/call`（`env exec` 走独立流式通道），以 `KK_EXECUTION_HANDLE` 作为 Bearer。句柄绑定当前执行 ID、回合 ID、冻结的会话 `cwd` 与允许操作清单；**命令返回、取消或超时后句柄立即失效**，且不随 Daemon 重启恢复。
- **二次复核与不重放**：除 `mcp` 在本机直接执行外，其余操作均由 Daemon 经当前 `READY` 连接的 `capabilities` 流转发给 Studio（不转发本机 Bearer）；Studio 每次独立复核执行状态与当前成员/资产权限。连接中断导致结果未知时绝不自动重放。

### 1.1 `space` — 查看当前协作空间目录

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli space inspect [--cursor <cursor>]` | 分页（每页 100 条）只读查看当前会话所在 ChatSpace 的目录元数据，后端实现见 [`ChatSpaceInspect`](../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceInspect.java)。 |

- **返回结构**：JSON 包含 `space`（`{id, title}`）、当前冻结的 `environmentId` 与 `cwd`、`parentId`、`entries` 与 `nextCursor`。
- **资源排序与钻取**：
  - 目录视图按 `GROUP → SESSION → CANVAS` 顺序返回（各 `Entry` 含 `kind`、`id`、`title`、`position` 与可选 `childrenCursor`）。
  - `GROUP` 与 `SESSION` 带 `childrenCursor`：传入 `--cursor <childrenCursor>` 可进入子分组，或查看目标 `SESSION` 下的公开分支（`kind = "BRANCH"`）。
  - `CANVAS` 为叶子项（`childrenCursor = null`），且拒绝将 `CANVAS` 作为游标 `scope` 传入。
- **游标与防越权**：游标格式为 `<spaceId>:<scope>:<parentId>:<afterKind>:<afterId>`（空位用 `-`）。游标只是分页偏移，不能访问当前空间之外的资源。

### 1.2 `session` — 读取与导出会话历史

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli session history [--thread <id>] [--cursor <cursor>]` | 按页（每页 100 条）读取目标用户 `Thread` 的完整可见消息路径。实现见 [`ExecutionSessionHistoryOperation`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ExecutionSessionHistoryOperation.java)。 |
| `kk-cli session export [<session-id>]` | 将目标 `Session` 内所有可见用户分支的当前快照渲染为 Markdown 文件写入受管 Temp。实现见 [`ExecutionSessionExportOperation`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ExecutionSessionExportOperation.java)。 |

- **`session history` 参数与输出**：
  - `--thread <uuid>` 缺省为当前执行所属的根 `Thread`；也可传入同空间内其他可见用户 `Thread` 的规范 UUID。
  - `--cursor <entryId>` 为上一页最后一条 `Entry` 的 UUID；返回 `{threadId, items, nextCursor}`，`items` 为标准 `HarnessSessionEntryDTO` 列表。
- **`session export` 参数与输出**：
  - `<session-id>` 缺省为当前 `Session`；指定同空间其他可见 `Session` UUID 时按同一权限复核。
  - 文件以 `session-<sessionId>-history.md` 原子发布到冻结会话工作区的受管 Temp 目录（`<cwd>/.kk-studio/temp/<environmentId>/<entryId>/`），stdout 返回 `{"path":"<宿主绝对路径>"}`，供 Agent 按需用 `read` 或 `grep` 分段检索。

### 1.3 `env` — 跨环境发现、文件复制与远程命令执行

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli env list` | 列出当前空间内该执行 Actor 可用（自有 + 共享）且未删除的 Environment 清单，输出 `{"environments":[{"id","name","ownerId","online"}]}`，不暴露任何配置或凭据。 |
| `kk-cli env cp --from <env> --to <env> <src> <dst>` | 在两个不同 Environment UUID 之间复制单个文件（`--from` 与 `--to` 须为不同规范 UUID）。实现见 [`env_copy.go`](../../environment/cmd/kk-cli/env_copy.go)。 |
| `kk-cli env exec --env <env> --workdir <dir> -- <cmd...>` | 在目标 Environment 指定的绝对 `workdir` 下执行外部命令，实时转发 `stdout` / `stderr` 并按远端退出码退出。实现见 [`env_exec_cli.go`](../../environment/cmd/kk-cli/env_exec_cli.go)。 |

- **`env cp` 传输与原子性**：
  - Studio 校验源和目标的权限并签发端到端授权。Daemon 可复用已有对等连接；新建连接时先走中继，条件允许时再尝试 P2P。源与目标之一为本机时走本地读取或本地原子发布（`publish-local`）。
  - 成功时输出 `{"operationId":"<uuid>","status":"COMPLETE"}` 并返回退出码 `0`；非 `COMPLETE`（如 `FAILED`、`UNKNOWN`）以非零码退出并输出 `operationId`。
- **`env exec` 退出语义**：
  - `--` 之后为完整 `argv`（不允许空命令）。目标端返回真实退出码时，CLI 直接以该数值退出；若远端因 `TARGET_CHANGED` 未启动、被终止无退出码或状态未知（`ExecNotStarted` / `ExecUnknown`），CLI 输出带 `operationId` 的诊断并以 `1` 退出，绝不隐式重试。

### 1.4 `mcp` 与 `plugin` — 工具发现与调用

| 命令 | 说明与契约 |
| --- | --- |
| `kk-cli mcp list [<server>] [--all-parameters]` | 列出宿主已启用 MCP 服务的工具（可按服务 ID 筛选）。 |
| `kk-cli mcp call <server>.<tool> [args...]` | 调用宿主机本地配置的 MCP 工具（在 Daemon 进程内执行，Studio 仅作准入授权）。 |
| `kk-cli plugin list [<plugin>] [--all-parameters]` | 列出当前执行 Actor 租约内可用的 Studio 插件工具（可按插件名筛选）。 |
| `kk-cli plugin call <plugin>.<tool> [args...]` | 经 Studio 转发执行插件工具，支持二进制文件参数签名直传与下载产物自动落盘。 |

两类工具命令共用 [`environment/internal/toolcli`](../../environment/internal/toolcli/args.go) 的统一参数解析与渲染规则：

- **列表展示**：按服务/插件名与工具名排序，以 TypeScript 风格输出签名与说明；可选参数超过 2 个时默认折叠，传 `--all-parameters` 展开全部参数。
- **调用标识符**：`<target>.<tool>` 按最长匹配前缀识别包含点号的服务/插件 ID。
- **参数形式（二选一）**：
  - 键值形式：`key=value`、`--key value`、`--key=value`。传 `--key @path` 读取本地路径：`mcp` 按有界 ≤ 1 MiB UTF-8 文本读入，`plugin` 按目标参数 Schema 自动区分文本读取或对文件参数经 Studio 签名 PUT 流式直传，并改写为操作级 `resource://files/<id>` 引用。
  - 整体 JSON 形式：`--args '<json-object>'` 或 `--args -`（从 stdin 读入 ≤ 1 MiB UTF-8 JSON 对象）；使用 `--args` 时不得混用其他键值参数。
- **输出与错误格式**：
  - 短文本直接打印至 stdout；内联图片/音频/二进制、超过 64 KiB 的文本及插件下载物原子落盘到 `<cwd>/.kk-studio/temp/<environmentId>/<entryId>/` 并输出绝对路径。
  - 工具级错误与参数错误统一输出结构化 JSON `{"target":"...","tool":"...","issue":"..."}` 至 stdout 并以退出码 `1` 退出；调用发出后断连无法确认结果时，固定报告结果未知且不自动重放。

---

## 二、宿主机守护与运维命令簇

本组命令无需活跃 Agent 回合，直接操作本机卡片目录、IDE 恢复存储或语言服务器库。

### 2.1 `daemon` — 卡片绑定、检查与常驻启动

| 命令 | 关键参数与行为 |
| --- | --- |
| `kk-cli daemon bind --studio <origin> --env <uuid> [--card-root <dir>]` | 从 stdin 读取一行一次性绑定码（交互终端自动关闭回显），向 `<origin>/api/daemon/bind` 兑换凭据；仅接受受信 HTTPS 或回环 HTTP 且不跟随重定向。成功原子写入 `daemon.json` 与 `daemon.token`（POSIX 目录 `0700`，两个文件均为 `0600`），并输出 `Environment card bound.`。拒绝覆盖正在运行的卡片（检查 `daemon.lock`）。 |
| `kk-cli daemon start <name\|uuid> [--card-root <dir>] [--runtime-dir <dir>]` | 按规范 UUID 或精确名称选择卡片（重名须用 UUID；可选参数跟在 selector 后）。独占取得 `daemon.lock`、启动本机 Execution IPC 并注册到 Studio。若 Studio 明确拒绝注册（如卡片失效或协议版本不兼容），向 stderr 输出停止说明并以 **`0`** 正常退出，阻止 systemd / launchd 无限重启。 |
| `kk-cli daemon check <name\|uuid> [--card-root <dir>]` | 离线检查卡片元数据、凭据与基础配置是否完整可读，不发起网络连接。 |

- **默认卡片根与锁策略**：默认位于 `~/.kk-studio/environments/<uuid>/`；可用 `--card-root <绝对路径>` 覆盖（目录及父链须对当前用户私有）。同一账号下各卡片的安装、更新、绑定与卸载由单一外层锁 `~/.kk-studio/environments/install.lock` 串行保护（官方安装器已持锁时，调用 `daemon bind` 传入内部标志 `--install-lock-held` 以复用外层锁，运行锁 `daemon.lock` 仍独立检查）。

### 2.2 `ide-recovery` — 本地 IDE 草稿恢复

实现位于 [`ide_recovery_cli.go`](../../environment/cmd/kk-cli/ide_recovery_cli.go)。仅读取 `--data-dir <绝对路径>` 下的持久化恢复记录（`<data-dir>/ide/recovery/`），**绝不加载卡片配置或凭据**，也不跟随符号链接、FIFO 或超过 16 MiB 配额的异常文件。

| 命令 | 平台支持与行为 |
| --- | --- |
| `kk-cli ide-recovery list --data-dir <dir>` | 输出 JSON `{"backups":[...]}`，每项都有 `viewId`。仅上一版本 `.prior` 输出 `prior: true`；目录项为普通文件且能读取其元数据时才输出 `bytes`。成功读取记录且时间戳有效时输出 `createdAt` 和 `complete`；读取出错或时间戳无效时输出 `problem`。永不输出草稿正文或文档路径。 |
| `kk-cli ide-recovery export <viewId>[.prior] <out.json> --data-dir <dir>` | 仅 Linux/macOS。独占（`O_EXCL`）以 `0600` 权限将校验通过的恢复 JSON 写出到恢复目录之外的新绝对路径，保留源记录。 |
| `kk-cli ide-recovery archive <viewId>[.prior] <out.json> --data-dir <dir>` | 仅 Linux/macOS。先获取 `daemon.lock`（Daemon 运行中返回忙错误），落盘 `fsync` 输出文件与目标目录后，再删除源记录并同步恢复目录。 |

### 2.3 LSP 管理与版本查询

实现位于 [`lsp_cli.go`](../../environment/cmd/kk-cli/lsp_cli.go)。

| 命令 | 说明 |
| --- | --- |
| `kk-cli --lsp-profiles` | 打印内置支持的语言服务器 Profile 列表（当前提供 `typescript-language-server-4.3.4_typescript-5.8.3`，仅 Linux/amd64；安装需要 `npm`，运行需要 Node.js 18 或更高版本）。 |
| `kk-cli --install-lsp <profile> <absolute-dir>` | 采样宿主登录 Bash 环境，将指定 Profile 的语言服务器安装到给定绝对目录。 |
| `kk-cli --lsp-config <profile> <absolute-dir>` | 校验已安装目录并打印标准 JSON `{"servers":{...}}`（含 `command`、`extensions`、`rootMarkers`、`firstMatchMarkers`），可直接填入 Studio 环境卡片的 LSP 配置。 |
| `kk-cli --version` | 输出 `kk-cli <version>`（对应当前发行版本）。 |

### 2.4 `skills` — 卡片技能管理

在宿主机使用 `kk-cli skills --env <uuid> <action>`。`--card-root <dir>` 指定卡片存储的父目录。只操作指定卡片，不写入原生 Agent 目录，也不执行仓库脚本。

| 动作 | 参数及效果 |
| --- | --- |
| `list` | 列出受管安装、本地目录及异常项。只保存名称的 Agent 配置不会因技能移除而改变。 |
| `discover <repository>` | 预览公开 HTTPS 仓库或 GitHub `owner/repo` 的候选。可指定 `--ref` 分支或 Tag，默认解析远端默认分支。 |
| `add <repository>` | 用 `--skill 'Review Notes'` 精确选择或 `--pattern 'git-*'` 按名称匹配，可重复。一次最多 32 个；使用完整 `--commit` 可指定已经确认的预览提交。 |
| `check` | 检查可用更新，使用 `--skill <name>` 限定名称。 |
| `update <name>` | 确认后升级。自动化可传 `--commit` 和 `--expected` 内容摘要；用 `update --all` 更新全部可更新项。 |
| `remove <name>...` | 确认后移除受管技能，`--all` 选择全部受管项。没有来源记录的本地目录不由该命令删除。 |

写入前核对来源与版本。交互预览时 `--yes` 表示同意本次预览，不能绕过冲突检查。通配符用引号包裹，不让 Shell 预先展开。远端引用移动或本地内容已改变时重新检查；中断后先 `list` 核对结果，不直接重发。批量操作按技能分别提交。卡片存在运行中或尚未确认退出的 Local 回合时，更新和删除会被拒绝。

---

## 三、内部辅助命令簇

以下子命令在 `main.go` 入口最先分派（不出现在 `--help` 中），仅供官方安装脚本、Daemon 运行时或 LSP 管理命令内部调用：

| 内部命令 | 调用方 | 职责与退出码约定 |
| --- | --- | --- |
| `kk-cli install-lock hold <abs-dir>` | `install.sh` / `install.ps1` | 独占获取 `<abs-dir>/install.lock`，向 stdout 打印 `locked` 后阻塞等待 stdin EOF 再释放退出；锁忙退出 **`75`**，I/O 失败退出 **`77`**，参数错误退出 **`2`**。 |
| `kk-cli install-lock wait <abs-dir> <sec>` | `install.sh` / `install.ps1` | 等待 `<abs-dir>/daemon.lock` 释放（超时 `0–3600` 秒），用于重装或卸载前确认 Daemon 已完全退出；超时退出 **`76`**，I/O 失败退出 **`77`**。 |
| `kk-cli __native-helper ...` | [`environment/internal/native`](../../environment/internal/native) | 受管子进程（Shell / LocalAgent / 探针）的隔离启动器与进程树回收器：Linux 使用 subreaper，macOS 采样 session 与后代进程，Windows 使用 Job Object，向父 Daemon 报告权威进程退出证据。 |
| `kk-cli __login-environment <nonce>` | Daemon、`--install-lsp`、`--lsp-config`（[`login_environment.go`](../../environment/cmd/kk-cli/login_environment.go)） | 在 `bash -lc` 登录 Shell 中通过 `exec` 启动，将完整环境变量按 `\x00kk-studio-login-env:<nonce>\x00` 定界写入 stdout。采样逻辑过滤临时变量（`PWD`/`OLDPWD`/`SHLVL`/`_`），调用方将结果用于宿主命令执行、LSP 安装或生成 LSP 配置。 |

## 参考文档

- [Mux](../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[Environment](README.md) · [系统设计](../system-design.md)
