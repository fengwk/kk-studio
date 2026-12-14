# Environment Daemon 安装与运行

Environment Daemon 把 Studio 的文件、命令、检索与 LSP 工具调用执行在你的主机上。**一张
Environment 卡片就是一套独立安装**：私有卡片数据、状态与配置默认目录、受管进程、操作锁与 OS 服务都由卡片的
canonical UUID 限定，同一用户的多个卡片互不共享、互不影响。Daemon 只做本机安装与运行，
**不执行任何远程主机操作**。

从 Studio 复制一条安装命令，在目标主机运行即可下载官方发行版、绑定卡片并启动受管服务。
Studio 保存的可编辑配置由运行中的 Daemon 在线接收，无需重新安装：Bash 与代理属于控制连接上的 foundation 配置，MCP、LSP 与 Local Agent 配置分别经能力通道应用。目标主机无需 Go、Node 或 JDK，
也无需克隆仓库、Git 或编译工具；发行归档另含 code-server 及其 Node 运行时，供 IDE 使用。

## 跨协议版本升级

当前 Studio 与 Daemon 的发行版本均为 `1.0.1`。

Studio 只接受控制协议 7。协议版本不匹配时，Studio 在注册阶段返回 `UNAUTHORIZED`，Daemon 停止运行，不会自动重连，也无法接收 Studio 在线更新。

在目标主机上[手动更新](#手动更新)到与 Studio 协议匹配的 `kk-cli` 发行版。若需重新绑定，从 Environment 卡片复制安装命令并在目标主机[重装](#重装与更换-studio-地址)。安装器会启动服务。用[受管程序](#固定布局与文件)的 `--version` 确认版本，检查卡片达到 `READY`，再验证一次工具调用。

## 控制协议与能力通道

Studio 与 Daemon 使用控制协议 7。Daemon 通过 Noise IK 连接 `/ws/daemon` 并完成注册，随后在 Mux `control` 流上保持管理连接。Daemon 就绪后，Studio 通过独立的 `capabilities` 流协商可用能力；只有协商完成的能力才可使用。

管理流与能力流分开：`control` 负责连接管理；`capabilities` 承载能力协商、工具调用、执行期 RPC 以及 IDE 与 Local Agent 控制，`agent-turn` 承载 Local Agent 回合事件和游标确认。能力协商被拒绝、未完成或能力流关闭会撤销业务能力，不会关闭仍有效的管理连接；卡片仍可保持在线并接收管理更新。能力不可用不等于管理连接失效。能力配置的协议细节见[连接与能力设计](../connection-refactor.md#62-路由调用与配置)。

## 连接授权与路线

需要浏览器或另一台 Daemon 连接目标环境时，Studio 先在目标 Daemon 的授权表登记 connection grant，并为具体操作登记 stream grant。Grant 以 Noise 握手证明的 32 字节 X25519 静态公钥为主体；connection grant 允许建立端到端连接，stream grant 则限制 `file`、`exec` 或 `ide-data` 的操作/视图引用及相应参数。Daemon 只接受已授权的开流，不信任 `OPEN` 自报授权范围。

```mermaid
flowchart LR
    Need[需要文件、命令或 IDE] --> Grant[Studio 下发 grants]
    Grant --> Ack[Daemon 应用并确认]
    Ack --> Relay[经 Studio relay 建立 Noise IK + Mux]
    Relay --> P2P{允许且打洞成功?}
    P2P -->|是| Direct[新流使用 P2P]
    P2P -->|否| RelayUse[继续使用 relay]
    Direct --> Existing[在途文件与命令继续走 relay]
    Direct --> IDE[IDE 持久连接经 P2P 重连]
```

Studio 以递增序号发送 `GRANT_UPDATE`，Daemon 应用后回 `GRANT_ACK`；Studio 在确认前不向请求方发放连接目标/成功结果。每项授权在 Daemon 应用后 10 分钟到期，Studio 每 60 秒续期。撤销或到期的 stream grant 关闭其已准入流，connection grant 撤销或到期则关闭该主体的端到端连接。网络中断时未续期的授权最多保留至租期结束。

撤销授权时，只要该实例上同一主体还有 stream grant，Studio 就保留其 connection grant。未被撤销的已提交条目和未超时的待确认新增条目都计入。Studio 逐条复核该 Daemon 实例上的活动 relay，只关闭已无对应 connection grant 的 relay。

首次连接走 relay；若网络策略允许，浏览器与 Daemon 在后台通过 Studio 转发完整 SDP offer/answer 协商 P2P，之后建立独立的 Noise IK + Mux DataChannel 会话。P2P 建立后，新流走 P2P，在途文件与命令仍走 relay，排空后关闭 relay。稳定路线在 `Relay` 与 `P2P` 之间切换时，浏览器关闭仍走另一条路线的所有 IDE 数据流，由受管工作台重连。P2P 失败或断开时仍有需要则回到 relay，并继续退避重试。连接空闲 60 秒后释放。环境所有者可在环境设置中启用 relay-only；非 owner 的连接此时不进行 P2P。部署若需 P2P，应为 Daemon 主机配置可达的入站 UDP，并在系统网络设置中提供 STUN URL；固定 UDP 端口时该 Daemon 的 P2P 连接共用此端口。同一宿主的对等端也能尝试 Daemon 公布的回环地址候选。

浏览器以 `/ws/client?build=<release version>` 声明其前端构建版本。版本与 Studio 发布版本不符时，Studio 接受 WebSocket 后以 close code `4000`、reason `STUDIO_VERSION_CHANGED` 关闭；浏览器停止自动重连并提示刷新。遇到该提示时刷新 Studio 页面，不需要重装 Daemon。

`env cp`、`env exec` 与浏览器上传使用获准的目标 Daemon 实例。若中继在开流前返回 `TARGET_CHANGED`，本次操作未启动，不会迁移到另一实例。环境重新就绪后，重新发起命令或上传。

## 同一台机器接入多套 Studio

同一环境供多个 Workspace 使用时，不需要为每个空间安装 Daemon。需要同时连接两套**独立部署**的 Studio 时，在两边分别新建环境卡片，确认 UUID 不同，在目标设备分别执行两张卡片的安装命令。每张卡片有自己的凭据与 OS 服务，只连接绑定时指定的 Studio 地址。若要切换同一卡片的连接目标，见[更换 Studio 地址](#重装与更换-studio-地址)。

本地路径只按当前 OS 用户和卡片 UUID 区分，不含 Studio 地址。如果第二套 Studio 是从第一套数据库克隆的，不要在同一个 OS 账号下用克隆出的同 UUID 卡片做第二套安装；这会命中第一套的目录和服务。不同卡片也不隔离 OS 权限，两套 Studio 不应接触彼此文件或本地 CLI 凭据时，分别使用隔离的 OS 账号或容器。

## 前置条件与平台

主机需要 **Bash** 与对应平台的服务管理工具，并须能访问 Studio 和 GitHub（下载安装器及发行归档）。安装器与 Daemon 都不自动安装语言服务器或包管理器；
LSP client 已内嵌在 Daemon 发行中。只有可信的用户与 Agent 才应取得 Environment 的宿主权限；
Studio 对外入口的 TLS 与访问控制见[部署与运行](deployment.md)。

| 平台 | 额外条件 | 每张卡片的常驻方式 |
| --- | --- | --- |
| Linux | 可用的 `systemctl --user`，curl 与 `sha256sum` 或 `shasum` | `kk-cli-<UUID>.service` 通过每卡片 `managed-launcher.sh` 启动 Daemon 并恢复未完成的更新事务 |
| macOS | 已登录桌面，可用的 `gui/$(id -u)` 域；curl 与 `sha256sum` 或 `shasum` | `fun.fengwk.kkstudio.kk-cli.<UUID>` LaunchAgent 通过每卡片 `managed-launcher.sh` 启动 Daemon 并恢复未完成的更新事务 |
| Windows 10/11 | PowerShell 5.1 或 7、ScheduledTasks 模块、可用的 Bash（Studio 卡片可指定绝对路径，或由服务 PATH 解析） | 当前用户的 AtLogOn Daemon 计划任务仅在该用户交互登录期间运行；另有独立更新恢复计划任务处理未完成事务 |

Linux 注销后要持续运行，由管理员开启 `loginctl enable-linger <用户名>`，安装器不代为开启。
macOS 纯 SSH 会话如果没有图形登录域，不能安装 LaunchAgent。Windows 的 Bash 可来自 Git for
Windows 或兼容实现，这是命令工具的解释器要求，不需要用 Git 克隆源码；计划任务是普通
AtLogOn 任务，不是 Windows Service，重启设置只是尽力而为，Task Scheduler 也不捕获
stdout/stderr。

## 在 Web 中配置、安装并绑定卡片

Environment 卡片由创建者管理。要连接另一台电脑，请通过 HTTPS 打开 Studio；同一台电脑可使用 localhost。先按[平台要求](#前置条件与平台)准备目标电脑。

1. 在 Studio 的设置 → Environment 创建卡片，按需填写 Bash、代理、MCP、LSP 与 Local Agent 配置并保存。
2. 打开卡片的安装弹窗，选择目标系统，点击「复制安装命令」。
3. 在要连接的电脑上打开 Bash（Linux/macOS）或 PowerShell（Windows），粘贴并运行。安装完成后回到 Studio，等卡片显示「已连接」即可使用。

请在 30 分钟内运行命令，不要分享它。剪贴板复制失败时，可用只读命令框旁的按钮复制同一条命令。若命令已失效，再点「复制安装命令」生成新命令；这会使上一次生成的命令失效。

## 安装器契约

Studio 的安装命令请求与卡片和目标 OS 对应的包装脚本。通过 HTTPS 或回环 HTTP 打开 Studio 时，命令使用页面 origin；通过非回环 HTTP 打开时，弹窗生成指向 `http://localhost:<port>` 的命令（默认端口省略），仅能在 Studio 主机上使用。

脚本 GET 根据请求 origin 生成响应。对 HTTPS 或回环 HTTP，包装脚本在私有临时目录下载 `https://raw.githubusercontent.com/fengwk/kk-studio/v<version>/scripts/daemon/install.sh`（Windows 为 `install.ps1`），其中 `<version>` 是当前 Studio 指定的 Daemon 发行版本，并以卡片 UUID、发行版本和 Studio origin 调用 `install`。直接以非回环 HTTP 请求时，返回的安装脚本只提示通过 HTTPS 打开 Studio 后重新复制命令，并以失败退出，不下载安装器。

Linux/macOS 命令用启用 `pipefail` 的 Bash 子 shell 将 `curl -fsSL` 的响应交给 Bash 执行，并以 `KK_STUDIO_BIND_CODE` 传入绑定码；Windows 命令在 PowerShell 脚本块中设置同名环境变量，下载并执行响应，在 `finally` 中移除变量。绑定码随进程环境传入官方安装器，不进入 URL 或脚本响应。若入口另有浏览器登录门禁，允许目标主机直接访问安装和卸载脚本 GET 以及兑换码的 `POST /api/daemon/bind`；签发码的 POST 与其它管理 API 仍需鉴权。

排错或维护时可直接调用对应版本的官方安装器（`install` 还需在进程环境中提供一次性绑定码）：

```text
# Unix
bash install.sh install --env <UUID> --version <version> --studio <origin>
bash install.sh update --env <UUID> --version <version>
bash install.sh status --env <UUID>
bash install.sh uninstall --env <UUID> [--delete-card-data]
bash install.sh help

# Windows（PS 5.1 与 PS7 参数一致）
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 install -Env <UUID> -Version <version> -Studio <origin>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 update -Env <UUID> -Version <version>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 status -Env <UUID>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 uninstall -Env <UUID> [-DeleteCardData]
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 help
```

`--env` / `-EnvironmentId`（别名 `-Env`）对 `install`、`update`、`status`、`uninstall` 均必填，值为卡片的 canonical UUID。`--version` / `-Version` 对 `install` 与 `update` 必填，取不带 `v` 前缀的明确发行版本。`--studio` / `-Studio` 只用于 `install`，且为必填项。安装器校验地址形状，HTTPS 或回环 HTTP 的信任检查由 `kk-cli` 在绑定时执行。

官方安装器启动时读取 `KK_STUDIO_BIND_CODE` 并从进程环境中移除，只通过 stdin 将绑定码交给暂存的 `kk-cli daemon bind --studio <origin> --env <uuid>`。绑定码不进入 `kk-cli` 的参数、环境或诊断记录；卡片元数据与注册凭据由该子命令写入私有卡片存储。

`DAEMON_VERIFY_TIMEOUT_SECONDS`
（默认 30）与 `DAEMON_VERIFY_STABLE_SECONDS`（默认 3）可覆盖启动与稳定性验证窗口，均须十进制
非负整数；0 表示立即检查，不等待对应窗口。

### 执行流程与预检

安装器先检查平台、卡片 UUID 和受管服务归属，再下载发行归档，校验 SHA256、所需文件与 `kk-cli` 版本。同名非受管服务不会被覆盖。归档包含 `kk-cli`、受管 code-server 及其 Node 24、LocalAgent bridge、IDE 扩展、运行时清单与法律文件。code-server 在[打包时](development-and-testing.md#daemon-安装与发行归档回归)从经校验的固定上游资产派生。

- **首次安装：** 校验归档后先绑定，由绑定创建卡片目录；然后取得 `install.lock` 并暂存程序，确认运行锁可用后检查卡片。
- **重装或更换 Studio 地址：** 保留或复用卡片目录，但重新兑换绑定码并替换注册凭据；旧凭据随绑定成功失效。安装器停止原服务、确认运行锁释放后再绑定并检查卡片。
- **更新：** 不绑定、不轮换凭据。更新是独立的受管事务：先检查当前卡片与候选程序，再记录可恢复事务状态，随后停止旧 Daemon、发布候选程序并验证目标实例；失败时恢复先前程序与受管状态。

预检使用 `daemon check`，只读检查卡片是否可用。首次安装或重装后，安装器启动受管服务；Studio 页面确认 `READY` 才表示环境已连接。更新还须通过目标版本的启动与稳定性验证。若安装或更新失败，安装器按受管流程恢复先前程序与服务；重新绑定成功后签发的新凭据不会因后续安装失败而撤销。

受管更新在替换程序前准备恢复点；若发布、启动或稳定性验证失败，会回滚到先前版本并恢复服务。Unix 或 Windows 的受管恢复入口会处理未完成的更新；不要手工删除安装暂存目录。回滚不撤销绑定凭据或用户命令已产生的外部副作用。

安装器不创建 `backups/`、`.bak` 或按操作累积的程序、日志目录。重启会中断在途工具调用，已经发生的命令副作用不回滚；私有数据目录中的调用记录只保留去重身份与必要终态证明，不保存参数或普通结果载荷。重启后无法证明仍在执行的调用保持结果不确定，不会因重复派发而再次执行。

### Unix 安装进度

终端按实际执行顺序显示七个阶段：**检查环境与输入 → 解析版本 → 下载归档 → 校验解包配置 →
取得操作锁 → 停止发布启动 → 稳定性验证**。失败时显示停在哪一阶段，不会提前报告安装成功。
发行归档下载时，标准错误连接终端则显示 curl 进度条；标准错误被重定向或接入管道时只显示阶段文本，
不输出动态进度条。阶段完成不等于注册成功，最后仍须回 Studio 确认 `READY`。

Linux 启动前清除本卡片受管服务的旧失败计数，避免上一次启动限流阻挡新版本；仍保留 **300 秒内最多
5 次启动**的限制，不放宽限流，也不自动重试安装。

## 固定布局与文件

每张卡片的私有数据位于默认根 `~/.kk-studio/environments/<environmentId>/`（Windows 为
`%USERPROFILE%\.kk-studio\environments\<environmentId>\`）；运行时发行目录与卡片数据分开管理：

| 内容 | Linux / macOS | Windows |
| --- | --- | --- |
| 卡片元数据 | `daemon.json`（0600） | `daemon.json`（owner-only ACL） |
| 注册 token | `daemon.token`（0600） | `daemon.token`（owner-only ACL） |
| 运行锁 | `daemon.lock`（内核独占建议锁） | `daemon.lock` |
| 安装操作锁 | `install.lock`（内核锁，由独立 helper 持有） | `install.lock` |
| 受管程序 | `lib/kk-cli` | `lib\kk-cli.exe` |
| IDE 数据与恢复 | `ide/` | `ide\` |
| 操作暂存 | `.work/`（持锁修改，发布中断可保留待恢复程序） | `.work\` |
| 最近一次操作诊断 | `last-operation.json`（≤4 KiB） | `last-operation.json` |
| 日志 | Linux 走 journal；macOS `daemon.stdout.log` / `daemon.stderr.log` | Task Scheduler 不捕获 stdout/stderr |

手动执行 CLI 时使用 `~/.kk-studio/environments/<uuid>/lib/kk-cli`（Windows 为 `%USERPROFILE%\.kk-studio\environments\<uuid>\lib\kk-cli.exe`）。命令示例中的 `<uuid>` 用该卡片的实际 UUID 替换。更新、卸载或修复卡片 A 不影响卡片 B 的服务与状态。

默认卡片存储根为 `~/.kk-studio/environments/`（Windows 为 `%USERPROFILE%\.kk-studio\environments\`），每张卡片使用 canonical Environment UUID 作为目录名。`kk-cli daemon bind`、`start` 与 `check` 的 `--card-root <absolute-dir>` 可选择替代根；显式根目录及其父目录都必须是当前用户私有目录。每卡片目录为 `0700`，元数据与 token 文件为 `0600`；Windows 使用仅当前用户可访问的 ACL。卡片元数据与注册凭据由安装命令写入私有卡片目录。

Studio 卡片配置在线同步，无需重装。控制连接上的 `ENVIRONMENT_CONFIG` 只包含 `bash_executable` 与 `proxy_url`，Daemon 本地缓存也只保存这两个 foundation 字段；缓存不可读或校验失败会记录去敏警告并忽略，Daemon 以初始配置继续启动。MCP、LSP 与 Local Agent 各有自己的配置 proto 和应用结果，使用环境配置版本，不写入这份本地缓存。`daemon start` 不提供这些设置的命令行或环境变量覆盖。每卡片数据与运行目录相互隔离；卡片实例锁 `daemon.lock` 在整个 Daemon 生命周期持有。OS 服务与 `kk-cli daemon start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]` 使用同一入口，选项都跟在 selector 后。运行时发行目录包含 `kk-cli`、IDE 扩展与受管 code-server 运行时。

Daemon Temp 策略固定为每张 Environment 2 GiB、发布后 72 小时保留、每 30 分钟清理。Local 以冻结逻辑 cwd 解析 workspace，用于 Temp manifest、附件与 handoff 校验；传给原生 runtime 的 cwd 保持原值。执行持有恢复核对 manifest 身份，不读取用户工作区文件。条目缺失或身份不符时警告并逐项 prune；文件已删除或工作区已移动但条目仍在 manifest 时，不阻止恢复，该持有仍可能计数并受保护，直到退出确认或记录到期。

## 卡片设置与维护

Environment 卡片设置由 Studio 管理，修改后保存即可在线应用，不需重装。Bash 与网络代理由 foundation `ENVIRONMENT_CONFIG` 下发；MCP、LSP 与 Local Agent 各通过自己的 capability proto 及版本独立应用。MCP server 可设置 `enabled`（默认 true）、`description`、每次操作的 `timeoutSeconds`、工具 include/exclude 名称列表；stdio server 还可设置命令、参数、工作目录和环境变量，HTTP server 使用 URL 与请求头。未启用的 MCP server 不提供给 Daemon。LSP server 可分别启用或停用，并声明命令、扩展名、项目根标记、首个匹配标记与环境变量。应用结果按能力分别跟踪已应用版本和错误；当前 READY 连接报告配置错误时，该状态会在 READY 租约围栏下持久化。卡片列表会标出出错能力、字段和“仍在使用之前的配置”；配置编辑弹窗也会在对应能力设置旁提示字段与仍在使用旧配置。管理弹窗显示 foundation 配置的已应用版本及错误码/字段。修正对应字段后保存即可重试。配置值和秘密不会作为配置错误回显。协议细节见[连接与能力设计](../connection-refactor.md#62-路由调用与配置)。

安装弹窗用当前卡片签发一次性绑定码，不读取注册凭据。配置保存与签发是独立操作；若复制安装命令时遇到版本冲突，在弹窗刷新后重新复制。

## 可选 LSP

Daemon 内置 LSP 客户端；在 Studio 的 Environment 卡片设置中为每个语言服务器声明命令、扩展名、项目根标记、首个匹配标记与环境变量，并可独立启用或停用 server。LSP 配置由独立 capability proto 应用；未启用相应 server 或未配置服务器时，相关文件类型的 LSP 查询会显示不可用，但文件、命令与检索功能仍可使用。Daemon 用采样的 Bash 登录环境查找并启动语言服务器，server 配置的 `env` 覆盖同名登录变量。JDTLS 客户端在内部启用 `extendedClientCapabilities.classFileContentsSupport`。修改登录配置后重新保存卡片以应用 LSP 配置，或重启 Daemon。

Daemon CLI 提供固定 TypeScript profile（仅已验证的 Linux/amd64），可查询 profile、安装材料并生成可填入卡片设置的服务器配置：

```bash
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" --lsp-profiles
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" --install-lsp typescript-language-server-4.3.4_typescript-5.8.3 "$HOME/.local/share/kk-studio/lsp"
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" --lsp-config typescript-language-server-4.3.4_typescript-5.8.3 "$HOME/.local/share/kk-studio/lsp"
```

安装需要 Node.js 18+、npm 和网络访问。安装目录须为当前用户可写的绝对路径；已存在材料不会覆盖。命令使用当前用户登录环境中的 PATH 查找 npm 和 Node.js，因此请先确认登录配置已包含这些程序。Windows 可在卡片设置中使用 Node 与语言服务器入口的绝对路径。Neovim/Mason 用户可直接使用本机已安装的服务器。LSP server 的 `env` 是普通配置；MCP 的 stdio `cwd` 可用绝对路径、`~` 或 `~/...`，home 展开取自采样的 Bash 登录环境。MCP stdio 可执行文件也由该登录环境的 PATH 解析；未配置 `cwd` 时沿用 Daemon 进程的工作目录，server 的 `env` 覆盖同名登录变量。每个 MCP server 的操作超时包含连接建立与工具枚举；未配置时为 120 秒。工具过滤先应用非空 include，再移除 exclude 中的工具。修改服务器配置后保存卡片并检查 LSP 配置状态。

## 网络代理

在 Studio 的 Environment 卡片设置该卡片的代理。代理由 foundation 配置下发，只影响该 Daemon，不共享给 Backend 或同一用户的其他卡片；设置为不使用代理时，Daemon 直接连接。Bash、LSP、code-server 和 IDE 终端使用各自的宿主进程环境。

若代理修改导致 Daemon 失联，先在 Studio 修正设置，再恢复主机到 Studio 的网络可达性，让 Daemon 重连并接收修正。Backend 自身的模型、插件与存储请求由 Studio 的系统设置 → 网络单独管理。Studio 地址变更时按[更换 Studio 地址](#重装与更换-studio-地址)操作。

## 验证与 READY

首次安装或重装时，安装器默认等待 30 秒；只有本次启动的 Daemon 已通过 Studio 注册并发出 `READY`，且服务连续运行 3 秒，才提示「安装完成，环境已连接到 Studio」。此检查用于安装或重装，不代表在线更新已经提交；更新还需满足[受管在线更新](#受管在线更新)中的稳定性验证。之后的实时连接状态以 Studio 为准。用 `status` 或系统命令检查主机侧状态：

| 平台 | 主机侧检查 | 日志 |
| --- | --- | --- |
| Linux | `systemctl --user is-active <card-service>` | `journalctl --user -u <card-service> -n 50 --no-pager` |
| macOS | `launchctl print gui/$(id -u)/fun.fengwk.kkstudio.kk-cli.<UUID>` | `~/.kk-studio/environments/<UUID>/daemon.stdout.log` 与 `.stderr.log` |
| Windows | `install.ps1 status -Env <UUID>` 或 Task Scheduler | Task Scheduler **不捕获 stdout/stderr** |

`status` 只读，不启动服务。退出码 `0`：Linux active、macOS loaded、Windows Running；`1`：未安装
或不是受管安装；`3`：已有受管安装但未达到上述状态（macOS loaded 甚至不保证进程仍存活）。

**注册是否成功必须在 Studio 的 Environment 页面确认 `READY`**。连接状态与配置应用状态分别显示；能力配置失败不等于连接失败。卡片问题列表显示能力和字段，管理弹窗提供 foundation 配置的应用版本及错误码/字段，配置编辑弹窗在对应能力设置旁列出问题字段和旧配置提示；修正对应卡片设置并保存后可重新应用。未 READY 时环境能力不可用。

若 Studio 在注册时永久拒绝（`UNAUTHORIZED`），Daemon 即使此前已达到 READY 也会停止。`kk-cli daemon start` 在 stderr 说明原因与处置，并以状态 `0` 退出；服务停止且不会自动重启。请核对 Studio 地址与 Daemon 协议版本，按需[重装](#重装与更换-studio-地址)或[手动更新](#手动更新)，安装器会启动服务。注册暂不可用（`UNAVAILABLE`）时，Daemon 保留原凭据，在当前进程内按退避重连。

运行状态快照中的每次内容变化都会推进 revision，Studio 对同 revision 的快照要求内容完全一致。确定在派发前拒绝的调用会先记录调用身份，再发送可重放的 FAILED 与真实未启动的 EXECUTION_EXITED 证明。Studio 仅在 listener 成功接受该退出事实后发送 `EXECUTION_EXIT_ACK`；ACK 确认的是退出事实已可靠接收，不表示工具结果已被消费。Daemon 只有终态、真实退出事实和 ACK 均已持久记录后才回收调用记录；未 ACK 的退出事实会在 READY 后重放。Studio 重启或本地跟踪淘汰后，仅当持久账本存在同环境、REMOTE 且状态为 REMOTE_ACKNOWLEDGED 的退出凭证时才补发 ACK；没有该凭证的未知调用不会被确认，已登记的不同 Daemon 代次也不能绕过实例围栏。调用记录上限为 1024 项，未确认记录不会被驱逐，容量耗尽时新调用暂不准入，待事实确认并回收后恢复。READY 前收到 RECOVER 时 Daemon 返回连接级错误并关闭连接，调用方可在重连 READY 后重新恢复；真正未知的调用仍以不确定结果处理，不会伪造未执行证明。

连接状态与配置应用状态在 Environment 页面分别显示；按页面状态检查网络、服务及具体能力的配置错误。

## 管理身份与冲突处理

安装器只管理**当前用户、当前卡片**且带所有权标记的服务定义：

| 平台 | 所有权检查 |
| --- | --- |
| Linux | unit 首行必须是 `# Managed by scripts/daemon/install.sh`，且 ExecStart 指向本卡片的受管启动器与参数 |
| macOS | plist 第二行必须是 `<!-- Managed by scripts/daemon/install.sh -->`，且参数指向本卡片路径 |
| Windows | 任务 Description 必须精确等于 `Managed by scripts/daemon/install.ps1; ownerSid=<当前 SID>; environmentId=<UUID>` |

检查顺序在下载与写入之前。同名服务存在但标记不匹配、定义是符号链接/非普通文件、属主不是当前
用户、定义引用了其它卡片的程序或配置时，安装或卸载会拒绝并报告原因、服务定义路径或任务名，以及
一条检查命令。安装器**不会删除未知程序发行目录或数据，也不会伪造所有权标记**；标记只用于识别管理
归属，不能通过手工补标记授权接管。

每张卡片独立受管，同一 OS 用户可安装多张卡片；它们各自继承启动用户的文件与命令权限，没有文件系统
沙箱。只把 Environment 开放给可信的 Studio 用户和 Agent；`process.exec` 的 `workdir` 是调用目录，
不是权限边界，HOME 也不是默认工作目录。

## 修改设置、轮换凭据与更新

**修改 Daemon 设置不需要重装。** 在 Studio 的 Environment 卡片中修改设置并保存，Daemon 会在线接收更新。设置错误时按卡片提示修正后再次保存。

### 重装与更换 Studio 地址

要修复安装或轮换凭据，在同一张卡片上重新复制安装命令，并在原主机上用原 OS 账号运行。重装会中断正在执行的工具调用，请先等待这些调用结束。安装器会停止服务、重新绑定并启动服务；卡片 UUID 不变时保留本机用户数据，绑定成功后旧注册凭据失效。

Studio 地址变更时，通过新地址打开同一套 Studio，从该卡片复制安装命令，在原主机上运行，然后在新地址确认「已连接」。Daemon 只连接绑定时写入的 Studio origin；修改卡片设置不会切换地址。若要同时连接两套独立的 Studio，请[分别安装不同的卡片](#同一台机器接入多套-studio)。

### 受管在线更新

已受管的安装可以从 Web 直接触发一次**二进制在线更新**，无需重新复制安装命令。更新保留现有卡片身份和注册凭据，与首次安装及重新绑定是不同操作：

| 入口 | 契约 |
| --- | --- |
| `POST /api/platform/environments/{id}/update-daemon` | 发起一次受管更新；目标版本由运行中 Platform 的打包版本决定。响应 `{runtimeStatus, commandStatus}`，`commandStatus` 为 `CURRENT`（已是目标版本）、`IN_PROGRESS`（同一目标已在更新）或 `SENT_UNCONFIRMED`（命令已进入发送队列，Daemon 尚未确认）。目标不可用、已有更新在途或存在在途调用/工作时以冲突拒绝 |
| `GET /api/platform/environments/{id}/runtime` | 只读当前 owner 的运行快照，包含 Daemon 版本与更新进度 |

更新目标是**运行中 Platform 版本对应的官方 GitHub Release**：必须是非草稿、tag 匹配、五件套资产
齐全（`kk-cli-<tag>-<os>-<arch>.tar.gz`、其 `.tar.gz.sha256`、记录构建提交与归档摘要的 `.json`、`LICENSE`、
`THIRD_PARTY_NOTICES`）的完整发布，且制品地址就是官方地址。Daemon 收到目标版本后下载该 tag 的官方
安装脚本，由安装脚本校验官方归档及校验文件，并以 `update` 动作替换程序。

- 一个 Environment 同一时刻至多一次更新：Server 只在命令下发的短暂窗口内登记内存准入，发送返回后
  立即释放；最终互斥由本机 `install.lock` 保证。更新期间普通 capability 调用在起点被 busy 拒绝，
  连接仍保持认证。
- 受管更新开始前临时暂停原生进程监管：先停止受管原生进程并拒绝新启动。显式更新未能停止受管进程
  或准备安装器时，Daemon 恢复监管并报告 `FAILED`，可以再次发起更新。交接后若安装器报告失败且
  Daemon 仍在运行，也会恢复监管。成功交接后保持暂停，直到旧 Daemon 停止。
- 只有官方受管安装接受更新：Daemon 的 config/token/distribution 路径必须等于本卡片受管目录。
- Daemon 启动 **OS 级独立、短生命周期的任务**（Linux `systemd-run` 瞬时单元、
  macOS `launchctl submit` 瞬时 job、Windows 一次性计划任务），任务在目标服务作用域之外运行，
  服务停止后仍能继续。它先写 `ready`，收到 `permit` 后调用安装器 `update`。
- 更新下载使用当前 Environment 卡片的网络设置；下载期间的设置变更仍正常生效。
- 阶段回执只有 `ACCEPTED`、`PREPARED`（下载、校验与磁盘配置预检通过，可交给 OS 更新器）与
  `FAILED`，回执本身不表达成功。候选进程第一次 READY 也不代表事务成功：安装器必须在 120 秒内观察到**确切目标版本**的 READY 证明，并确认同一进程 PID 与同一管理连接代次在随后 60 秒持续在线，窗口结束时再取得新鲜证明。只有全部条件满足才提交事务并报告成功；任一条件不满足即回滚。安装器核验候选进程在管理连接上持续刷新、带目标版本、PID 与连接代次的就绪标记；进程存活或旧标记都不能代替这一证明。
- 更新事务在停止旧 Daemon 前记录恢复所需状态。候选程序验证失败或安装中断时，安装器回滚到先前版本并恢复服务；回滚不撤销注册凭据，也不回滚用户命令已经造成的外部副作用。失败原因可在 Environment 页面或主机侧诊断信息中查看。
- 受管在线更新通过已认证的控制连接下发；不能使用受管更新时，可在宿主手动更新。

### 手动更新

受管安装无法从 Web 更新时，在宿主上使用相应平台的安装器和明确的目标版本运行 `update`。安装器保留绑定与凭据，校验归档并检查现有卡片，再通过受管更新事务更换程序；成功须满足目标版本 READY 与同一进程、同一管理连接代际持续在线的验证，失败会恢复前一程序及受管状态。重启会中断在途工具调用，已经发生的命令副作用不回滚。

## 本地 IDE 草稿恢复

自动到期只在能取回备份时才回收 dirty 视图（规则见 [IDE 回收与撤权](../modules/ide.md#回收与撤权)），因此 Daemon 提供本地命令来查看、取回和归档已持久化的草稿。不读取卡片配置与 token，也不向终端打印草稿文本。`list` 与 `export` 不改变恢复记录；只有离线 `archive` 可以释放配额。导出和归档仅支持 Linux/macOS，副本权限为 0600；Windows 可以列出记录，但不自动回收 dirty 视图，而是延迟清理并保留现场。

`--data-dir` 指向该卡片的绝对状态目录，恢复记录位于 `ide/recovery/<viewId>.json`，其前一代记录位于 `ide/recovery/.<viewId>.prior`。Linux/macOS 示例：

```bash
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" ide-recovery list --data-dir '<absolute-data-dir>'
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" ide-recovery export '<viewId>' '<new-absolute-output-json>' --data-dir '<absolute-data-dir>'
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" ide-recovery export '<viewId>.prior' '<new-absolute-output-json>' --data-dir '<absolute-data-dir>'
```

Windows 可在 PowerShell 用 `& "$env:USERPROFILE\.kk-studio\environments\<uuid>\lib\kk-cli.exe" ide-recovery list --data-dir '<absolute-data-dir>'` 列出记录。

`list` 输出 JSON，只含每个记录的 `viewId`、`createdAt`、`complete`、普通文件的 `bytes`（磁盘上 JSON 的字节数）与去敏的 `problem`；同一视图的 prior 记录额外带 `prior: true`，并与对应的 canonical 记录相邻排列。读取或校验失败的记录以带 `problem` 的条目出现，不让整个列表失败。`export` 先用同一读取器校验记录，再写入一个必须不存在的绝对路径文件，从不覆盖已有文件、不写入恢复目录内部，失败时不留下残片；输出行报告 `complete` 或 `incomplete`，以及导出的是 canonical 还是 prior 记录。

导出的 JSON 包含备份元数据，以及每个草稿的绝对文件路径与未保存的文本。需要你自行与工作区当前内容对比后再决定如何落盘。浏览器与 Studio 没有按任意路径恢复或覆盖工作区的入口，恢复不会代你应用改动。

### 离线归档并释放恢复配额

当配额不足或需要处理残留的 prior 时，先用 `list` 查看各条记录的 `bytes`。独立存储的 canonical 和 prior 都占配额；如果两个名字是同一文件的硬链接，不要把 `bytes` 相加当作实际占用。若要比较草稿，可以在 Daemon 运行时分别 `export`，再决定哪条记录应移出恢复目录。

先保存仍打开的视图中的修改，并停止 Daemon（见[前台诊断](#前台诊断)）。在恢复目录之外准备一个由自己控制的目录，指定一个尚不存在的绝对路径：

```bash
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" ide-recovery archive '<viewId>[.prior]' '<new-absolute-output-json>' --data-dir '<absolute-data-dir>'
```

使用 `<viewId>` 选择 canonical，或用 `<viewId>.prior` 选择 prior；即使 canonical 不存在，也可以单独归档 prior。`archive` 使用 Daemon 的数据目录锁，服务仍在运行或已有归档在执行时会拒绝操作。它先校验记录、写入私有副本并同步文件和目标父目录，成功后才移除指定源记录，不会替你选择、合并或批量清理。目标冲突或复制失败不会删除源；如果提示副本已保留但源清理失败，请保留该副本，并用 `list` 确认源是否仍在。确认剩余记录符合预期后再启动 Daemon。

## 卸载与数据保留

在 Studio 的卡片管理弹窗打开「卸载」，选择目标系统并复制卸载命令，在安装环境的主机上用原 OS 账号运行。命令会停止服务并移除本卡片的受管服务定义与程序，**默认保留**绑定文件、`ide/`、日志与其它用户数据。要恢复使用，在同一张卡片上重新复制并运行安装命令。在 Linux 上，服务退出并释放运行锁后，安装器先禁用自动启动，再删除定义和程序；禁用失败时可以修正后重试。

如确认不再需要本机卡片数据，在卸载时显式传入 `--delete-card-data`（Unix）或 `-DeleteCardData`（Windows）。安装器只清理该 UUID 的卡片目录，保留锁文件和 `last-operation.json`；此操作需要现有的受管程序来取得操作锁，不会清理其他卡片。

卸载是幂等的：服务定义已经缺失但程序仍残留时继续清理程序；两者都不存在时报告未安装并保留数据。
在 Linux 上，缺少受管服务定义时不尝试清理残留的启用链接。卸载不删除 Studio Environment 记录；
彻底删除前先评估历史引用，并按需手动清理。
Unix 若只剩 `.work/previous-lib` 而 `lib/` 缺失，先让受管启动入口完成恢复，再卸载。

数据目录持有 `daemon.lock`，同一卡片目录只允许一个 Daemon。命令与检索的较大输出写入对应工作区的
`<workspace>/.kk-studio/temp/<environmentId>/<entryId>/<filename>`；卡片数据目录的
`temp-manifest-v2/` 只保存清单。Daemon 启动时及每 30 分钟按清单清理，不扫描工作区。
条目发布 72 小时后不再接受新的读取租约；配额不足也可能提前回收，没有活跃写入、读取租约或执行持有的条目才可被清理。
模型历史中的绝对路径可能因此失效，需要留存的输出应另行保存。安装器不保留历史程序或配置副本。

## 参数与排错

完整用法以 [Unix 脚本](../../scripts/daemon/install.sh) 的 `help` 和
[Windows 脚本](../../scripts/daemon/install.ps1) 的 `help` 为准：

| 动作 / 参数 | Unix | Windows | 说明 |
| --- | --- | --- | --- |
| install | `install` | `install` | 需要卡片 UUID、发行版本、Studio origin 与一次性绑定码；安装并绑定该卡片 |
| update | `update` | `update` | 必填卡片 UUID 与目标版本；不接收配置或 token |
| status | `status` | `status` | 只读；退出码 0/1/3 见上 |
| uninstall | `uninstall` | `uninstall` | 移除受管服务与发行目录，保留私有卡片和用户数据 |
| help | `help` | `help` | 输出用法 |

若需在运行中的主机上检查卡片状态，使用受管程序：

```bash
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" daemon check '<uuid>'
```

Windows PowerShell 用 `& "$env:USERPROFILE\.kk-studio\environments\<uuid>\lib\kk-cli.exe" daemon check '<uuid>'`。

| 现象 | 处理 |
| --- | --- |
| 安装命令已失效 | 命令已使用、已过期、已被新命令替换或绑定码不匹配；回到 Studio 为该卡片重新复制完整安装命令 |
| 无法与 Studio 完成连接 | 按终端中的错误检查目标主机能否访问 Studio，确认 HTTPS 证书受信；修正后重新复制并运行安装命令 |
| 卡片未找到或 selector 重名 | 确认 OS 账号和卡片 UUID；手动执行 `daemon start` 或 `daemon check` 时用 UUID 定位卡片 |
| 卡片绑定信息无效 | 在正确的 Studio 地址打开该卡片，重新复制并运行安装命令 |
| GitHub 下载或 SHA 校验失败 | 检查网络、宿主代理与 release 是否含成对资产；不要跳过校验，现有受管安装保持不动 |
| `unmanaged unit` / `unmanaged plist` / `unmanaged Scheduled Task` | 按[管理身份与冲突处理](#管理身份与冲突处理)确认归属，检查、导出、停止并移开非受管定义；不要伪造所有权标记 |
| `该环境的另一个安装操作正在执行` | 同一卡片已有 install/update/uninstall 持锁；等待其结束，不要删除锁文件 |
| `服务停止后仍持有运行锁` | 目标进程未在窗口内退出；检查进程与日志后重试，不放宽检查、不强行删锁 |
| 卡片文件权限失败 | Unix 确认卡片目录与文件属主权限；Windows 检查当前用户 ACL。不要手工放宽私有卡片权限 |
| `服务启动失败` / `start-limit-hit` | 查看服务状态与本次启动日志，先处理退出原因；重新运行安装器会清除旧失败计数，无需放宽启动限流 |
| 服务存活但未 READY | 核对 Studio 地址、网络与代理，按需检查卡片绑定；Linux 看 journal，macOS 看卡片日志，Windows 用前台复现 |
| 卡片列出配置问题 | 按列出的能力和字段修正卡片设置并保存；列表说明仍在使用之前的配置。管理弹窗可查看 foundation 配置的应用版本及错误码/字段；MCP、LSP 与 Local Agent 的应用状态分别处理 |
| LSP 显示未安装或查询失败 | 检查卡片中的服务器设置、登录环境中的程序路径（改登录配置后重新保存卡片或重启 Daemon）及服务器依赖 |
| WebSocket close code 1010 | 终止浏览器侧 WebSocket（`/ws/client`）的代理层启用 `permessage-deflate`（Daemon 与 Studio 之间的 WSS 不协商压缩扩展） |

若提示「尚未确认连接到 Studio」，请查看卡片的连接状态与配置错误，并检查目标主机到 Studio 的网络。安装失败时优先看终端报错和卡片目录中的 `last-operation.json`（若已写入）；重装后若仍未连接，排除故障并在 Studio 重新复制安装命令。

分享服务状态或日志前请去除凭据与带凭据的 URL；运行安装命令时请关闭 shell 调试回显。

### 前台诊断

先停止受管服务，避免实例锁冲突，再以前台方式运行同一 Daemon 入口；`Ctrl-C` 结束：

```bash
"$HOME/.kk-studio/environments/<uuid>/lib/kk-cli" daemon start '<uuid>'
```

Windows PowerShell 用 `& "$env:USERPROFILE\.kk-studio\environments\<uuid>\lib\kk-cli.exe" daemon start '<uuid>'`。

用[受管程序](#固定布局与文件)的 `--help` 查看顶层命令，`daemon --help` 列出 `bind`、`start` 与 `check` 用法。`--card-root <absolute-dir>` 可用于这三个 daemon 子命令，`--runtime-dir <absolute-dir>` 仅用于 `start`，且须跟在 name/UUID selector 后。Studio 卡片配置通过在线协议下发；`daemon start` 不提供这些设置的命令行或环境变量覆盖。LSP 安装辅助命令与 `ide-recovery list|export|archive` 是顶层 helper（见[可选 LSP](#可选-lsp)与[本地 IDE 草稿恢复](#本地-ide-草稿恢复)）。心跳、重连与最大退避没有公开开关；工具执行超时由调用方提供。

Agent 执行期间，`kk-cli mcp call` 可在 Daemon 与 Studio 失联后的 15 秒授权宽限内调用宿主工具；因授权过期在发送前被拒时，CLI 报告未执行。若调用已发出后断连而无法确认结果，CLI 报告未知且不自动重试。`kk-cli env exec` 若收到目标已终止的确认但没有退出码，会报告已终止并附操作 ID。命令与授权细节见 [Daemon 模块](../modules/daemon.md#kk-cli-卡片与执行期入口)。

上级：[系统设计](../system-design.md)。协议与执行实现：[Environment Daemon](../modules/daemon.md)、
[Harness Environment](../modules/harness-environment.md)。容器内运行见
[部署与运行](deployment.md)，开发验证见[开发与测试](development-and-testing.md)。
