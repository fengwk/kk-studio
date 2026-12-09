# Environment Daemon 安装与运行

Environment Daemon 把 Studio 的文件、命令、检索与 LSP 工具调用执行在你的主机上。**一张
Environment 卡片就是一套独立安装**：私有卡片数据、状态与配置默认目录、受管进程、操作锁与 OS 服务都由卡片的
canonical UUID 限定，同一用户的多个卡片互不共享、互不影响。Daemon 只做本机安装与运行，
**不执行任何远程主机操作**。

在 Studio 保存卡片配置后，在主机安装官方发行归档中的唯一可执行文件 `kk-cli`，再运行绑定命令建立本地私有卡片。
安装文件只负责部署 `kk-cli` 与运行时分发，不接收卡片配置或 token 文件；绑定码单独通过私密提示兑换。
Studio 保存的可编辑配置由运行中的 Daemon 通过控制连接接收，无需重新安装。目标主机无需 Go、Node 或 JDK，
也无需克隆仓库、Git 或编译工具；发行归档另含 code-server 及其 Node 运行时，供 IDE 使用。

## 跨协议版本升级

`3.0.0` 使用控制协议 6，与 `2.0.0` 的协议 5 不可混用。旧 Daemon 在注册时被拒绝，不能依赖 Studio 在线更新。先在旧部署结束 Local 回合并确认退出，保存必要的 Temp 附件和 IDE 草稿，再按[空库重建与恢复](deployment.md#空库重建与恢复)准备新 Studio。在目标宿主使用与新 Studio 同版本的发行包和本机安装器。空库中的 Environment 必须使用新的 Environment UUID 重新绑定，以使用新的卡片数据目录；旧 `local-turns` journal 不会导入、迁移或兼容。相同 UUID 的重绑会复用原卡片数据，不是跨格式升级路径。确认 `kk-cli --version`、卡片 `READY` 与实际工具调用后再切换用户入口。

旧 Local 执行计划不能在新版恢复。若运行记录报 `LOCAL_PLAN_INCOMPATIBLE`，新版不会重发旧输入，也不会把不兼容视为进程已退出。

旧 Temp 清单和文件保留原样。新版只管理 `temp-manifest-v2` 登记的条目，旧条目不自动导入、下载或清理。需要留存的文件在升级前另行保存；确认不再使用旧数据后，由实际文件所有者决定何时清理。

## 同一台机器接入多套 Studio

同一环境供多个 Workspace 使用时，不需要为每个空间安装 Daemon。需要同时连接两套**独立部署**的 Studio 时，在两边分别新建环境卡片，确认 UUID 不同，在目标设备分别安装运行时并为各卡片执行绑定命令。每张卡片只连接绑定时指定的 Studio origin，并有自己的凭据与 OS 服务；该 origin 不属于可编辑的 `daemonConfig`。更换连接目标需停止 Daemon，再为目标环境签发绑定码并运行 `kk-cli daemon bind --studio <new-origin> --env <uuid>`；这会切换该卡片的唯一连接目标，不会增加并行连接。

本地路径只按当前 OS 用户和卡片 UUID 区分，不含 Studio 地址。如果第二套 Studio 是从第一套数据库克隆的，不要在同一个 OS 账号下用克隆出的同 UUID 卡片做第二套安装；这会命中第一套的目录和服务。不同卡片也不隔离 OS 权限，两套 Studio 不应接触彼此文件或本地 CLI 凭据时，分别使用隔离的 OS 账号或容器。

## 前置条件与平台

主机需要 **Bash** 与对应平台的服务管理工具。安装器与 Daemon 都不自动安装语言服务器或包管理器；
LSP client 已内嵌在 Daemon 发行中。只有可信的用户与 Agent 才应取得 Environment 的宿主权限；
Studio 对外入口的 TLS 与访问控制见[部署与运行](deployment.md)。

| 平台 | 额外条件 | 每张卡片的常驻方式 |
| --- | --- | --- |
| Linux | 可用的 `systemctl --user`，curl 与 `sha256sum` 或 `shasum` | `kk-cli-<UUID>.service` 运行 `kk-cli daemon start <UUID> --runtime-dir <distribution-dir>` |
| macOS | 已登录桌面，可用的 `gui/$(id -u)` 域；curl 与 `sha256sum` 或 `shasum` | `fun.fengwk.kkstudio.kk-cli.<UUID>` LaunchAgent 运行同一启动命令 |
| Windows 10/11 | PowerShell 5.1 或 7、ScheduledTasks 模块、可用的 Bash（Studio 卡片可指定绝对路径，或由服务 PATH 解析） | 当前用户的 AtLogOn 计划任务运行 `kk-cli daemon start <UUID> --runtime-dir <distribution-dir>`，仅在该用户交互登录期间运行 |

Linux 注销后要持续运行，由管理员开启 `loginctl enable-linger <用户名>`，安装器不代为开启。
macOS 纯 SSH 会话如果没有图形登录域，不能安装 LaunchAgent。Windows 的 Bash 可来自 Git for
Windows 或兼容实现，这是命令工具的解释器要求，不需要用 Git 克隆源码；计划任务是普通
AtLogOn 任务，不是 Windows Service，重启设置只是尽力而为，Task Scheduler 也不捕获
stdout/stderr。

## 在 Web 中配置、安装并绑定卡片

Environment 卡片属于创建它的 User；只有卡片所有者可以读取和修改，管理员不获得额外访问权限。

1. 用自己的账号打开设置中的 [Environment](http://localhost:8080/settings/environments)，创建卡片并填写配置：名称创建后不可变；备注仅用于卡片展示与提示词；Bash、LSP 与代理按需配置。Studio 连接 origin 由绑定命令确定，不在卡片配置中编辑。保存卡片不代表宿主已连接。
2. 在卡片的安装弹窗中选择目标 OS 并执行二进制安装命令。安装下载并验证 `kk-cli`，不创建服务、卡片配置或 token。
3. 单独签发 **5 分钟有效**的一次性绑定码，在目标主机运行绑定命令。绑定码在私密提示中输入，不回显。通过可验证 Studio 身份的 HTTPS 或可信本机执行；后续 Noise 握手不能保护首次普通 HTTP 兑换。
4. 需要由 OS 服务托管时，在已绑定卡片上运行 standalone service installer 的 `install`，用 UUID 与发行版本作为参数；否则可在前台直接运行 `kk-cli daemon start <uuid>`。服务上线后在 Studio 的 Environment 页面确认 `READY`。

```sh
kk-cli daemon bind --studio https://studio.example.com --env <environment-uuid>
```

绑定码由 `POST /api/platform/environments/{environmentId}/bind-codes` 签发，请求为 `{expectedVersion}`，响应为 `{code, expiresAt}`；Studio 只保存绑定码 SHA-256 摘要。安装指引来自 `GET /api/platform/environments/{environmentId}/install-script?os=linux`（OS 可为 `linux`、`macos` 或 `windows`），不包含绑定码、配置或注册 token。脚本下载不需要 Cookie，只按目标 OS 生成指引。若通过非回环 HTTP 地址请求指引，安装脚本会给出可用的 localhost 绑定提示；从另一台主机连接时，请通过 HTTPS 打开 Studio 并使用 HTTPS origin。

`kk-cli daemon bind` 使用 `POST /api/daemon/bind` 兑换绑定码。绑定码只能使用一次；成功重绑会使此前注册凭据失效。若卡片已有 Daemon 正运行，绑定会被拒绝；先停止对应服务再绑定。过期、错误及重复使用均返回 `401 {"code":"BIND_CODE_INVALID"}`。请勿分享绑定码或临时凭据。

配置弹窗与安装弹窗相互独立：保存配置不签发绑定码，也不复制命令。保存发生版本冲突时提示刷新卡片版本后重试，保留当前草稿。绑定码签发失败时刷新卡片版本后重新生成；复制失败可重新生成绑定码与命令，已保存的配置不受影响。卡片“卸载”按钮生成只针对该卡片的卸载命令，不读取或保存配置，也不需要 code 或 token。

若外部入口要求浏览器登录，需允许目标主机访问 `/api/platform/environments/{environmentId}/install-script` 与 `/api/platform/environments/{environmentId}/uninstall-script`。两个 GET 脚本只接收 `os` 查询参数；签发绑定码的 POST 与其它管理 API 仍须受入口访问控制保护。

## 安装器契约

稳定命令契约（Advanced/排错时可直接调用）：

```text
# Unix
bash install.sh install --env <UUID> --version <version>
bash install.sh update --env <UUID> --version <version>
bash install.sh status --env <UUID>
bash install.sh uninstall --env <UUID> [--delete-card-data]
bash install.sh help

# Windows（PS 5.1 与 PS7 参数一致）
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 install -Env <UUID> -Version <version>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 update -Env <UUID> -Version <version>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 status -Env <UUID>
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 uninstall -Env <UUID> [-DeleteCardData]
powershell -NoProfile -ExecutionPolicy Bypass -File install.ps1 help
```

`--env` / `-Env` 对 `install`、`update`、`status`、`uninstall` 均必填，值为已绑定卡片的 canonical UUID。`--version` / `-Version` 对 `install` 与 `update` 必填，值为不带 `v` 前缀的发行版本；安装器**不解析 `latest`**，也不会下载可变的 main 分支安装器。`install`、`update`、`status`、`uninstall` 与 `help` 管理发行版及服务，未知或重复选项直接失败。Standalone service installer 按已绑定卡片 UUID 定位实例。二进制安装先部署经过校验的 `kk-cli` 与发行资源，再由用户执行 `kk-cli daemon bind` 完成卡片绑定；安装器不接收卡片或注册凭据文件。

`kk-cli daemon check <name|uuid>` 只读验证已绑定卡片的元数据、凭据与配置缓存，不启动服务或修改文件，也不要求停止正在运行的服务。安装器也在替换前运行此预检；预检失败时现有程序与服务不变。安装器按已绑定 Environment UUID 选择目标；卡片元数据与 token 保留在私有卡片存储中，安装器不接收或写入配置与凭据文件。

`DAEMON_VERIFY_TIMEOUT_SECONDS`
（默认 30）与 `DAEMON_VERIFY_STABLE_SECONDS`（默认 3）可覆盖启动与稳定性验证窗口，均须十进制
非负整数；0 表示立即检查，不等待对应窗口。

### 执行流程与预检

安装器沿用现有运行时发行版、安装锁、服务停止与更新流程；它按已绑定卡片 UUID 管理目标，不接收配置文件或 token 文件 envelope。绑定与重绑由用户通过 `kk-cli daemon bind --studio <origin> --env <uuid>` 执行，与发行版安装/更新分开。

1. 检查系统服务管理器、卡片 UUID 与受管服务归属。发现 `~/.kk-studio/daemon.json` 或 `~/.kk-studio/daemon.token` 等旧全局安装基线时拒绝操作，保留原文件供人工处理；同名非受管服务也不会被覆盖。
2. 下载并按发行版 SHA256 校验完整归档，检查清单与 `kk-cli` 版本。归档包含 `kk-cli`、受管 code-server 及其 Node 24、LocalAgent bridge、IDE 扩展、运行时清单与法律文件；下载与解包使用安装操作的暂存区。
3. 取得该卡片的安装操作锁，停止受管服务并确认 Daemon 已退出，再替换发行目录与服务定义。服务按 UUID 启动 `kk-cli daemon start <uuid>`。
4. `install` / `update` 后启动服务并验证本机进程；配置、凭据及用户数据保留在卡片目录。Unix 安装器将 `~/.local/bin/kk-cli` 链接到受管发行目录，Windows 将程序目录加入当前用户 PATH。

发行归档中的 code-server 已在[打包时](development-and-testing.md#daemon-安装与发行归档回归)从经校验的固定上游资产派生；安装器不在宿主重新应用主题或下载上游包。具体恢复与失败处理沿用安装器的当前版本行为，操作命令以安装器 `help` 为准。

Unix 新程序未能发布时，安装器将旧程序放回 `lib/`，不改配置、凭据和服务定义，也不自动重启已停止的服务。
若恢复失败，安装器报告 `.work/previous-lib` 的位置并保留该目录；强制终止时可能没有新诊断记录。
遇到 `lib/` 缺失且 `.work/previous-lib` 存在时，不要删除 `.work/`：先解决报出的权限或文件系统问题，
再用 `bash install.sh update --env <UUID> --version <version>` 重试同一卡片。安装器在锁内
先恢复旧程序再继续更新。如果新 `lib/` 已经发布，即使启动失败也不会自动回滚；排查服务后重新执行安装器。
Windows 安装失败不保留备份或自动回滚，发布后的故障可重新执行 `install` 修复。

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
| 程序发行目录 | `lib/`（Daemon 可执行文件与 `ide-extension/`） | `lib\` |
| IDE 数据与恢复 | `ide/` | `ide\` |
| 操作暂存 | `.work/`（持锁修改，发布中断可保留待恢复程序） | `.work\` |
| 最近一次操作诊断 | `last-operation.json`（≤4 KiB） | `last-operation.json` |
| 日志 | Linux 走 journal；macOS `daemon.stdout.log` / `daemon.stderr.log` | Task Scheduler 不捕获 stdout/stderr |

每个卡片的数据、状态与配置默认目录相互隔离；`--card-root` 可选择替代卡片存储根。更新、卸载或修复卡片 A 不影响卡片 B 的服务与状态。

默认卡片存储根为 `~/.kk-studio/environments/`（Windows 为 `%USERPROFILE%\.kk-studio\environments\`），每张卡片使用 canonical Environment UUID 作为目录名。`kk-cli daemon bind`、`start` 与 `check` 的 `--card-root <absolute-dir>` 可选择替代根；显式根目录及其父目录都必须是当前用户私有目录。每卡片目录为 `0700`，元数据与 token 文件为 `0600`；Windows 使用仅当前用户可访问的 ACL。卡片元数据 `daemon.json` 保存 `studioOrigin`、`environmentId`、`environmentName` 与 `studioPublicKey`；注册 token 单独保存在 `daemon.token`。

Studio 是 Bash、LSP、代理、MCP 与 LocalAgent 并发设置的唯一来源；它们不是 `daemon start` 的命令行或环境变量配置项。空的 `SETTINGS` 握手绑定连接的 Environment。Daemon 通过 `ENVIRONMENT_CONFIG` 接收完整配置，并在卡片目录中以 `configuration-<issuer hash>.json` 私有缓存已接受快照。缓存内容是规范化的协议 `DaemonConfiguration`，不含 `mcp_servers`，因此 MCP 设置与凭据不写入该缓存。issuer hash 由绑定的 Studio origin 与公钥确定；更换 issuer 不读取旧 issuer 的配置缓存。Daemon 重启时以缓存代理建立连接，再校验同版本快照并接收 MCP 设置。`kk-cli daemon check` 与 `daemon start` 共用配置缓存加载与校验：损坏、权限不符或属于其他 Environment 的当前 issuer 缓存会报错。预检发现未完成的重新绑定时会报错，不恢复凭据；若重新绑定已中断，可用 `daemon start` 在加锁后恢复。Daemon Temp 策略固定为每张 Environment 2 GiB、发布后 72 小时保留、每 30 分钟清理。Local 以冻结逻辑 cwd 解析规范真实 workspace，用于 Temp manifest、附件与 handoff 校验；传给原生 runtime 的 cwd 始终保持原冻结逻辑值。执行持有恢复仅核对 journal 中的 manifest 身份（entry ID、文件名、规范 workspace），不访问用户工作区文件。manifest 条目缺失或身份不符时警告并逐项 prune；文件已删除或工作区已移动但条目仍在 manifest 时，不阻止恢复，该持有仍可能计数并受保护，直到退出确认或记录到期。

卡片实例锁 `daemon.lock` 在整个 Daemon 生命周期持有；OS 服务与 `kk-cli daemon start <name|uuid> [--card-root <absolute-dir>] [--runtime-dir <absolute-dir>]` 使用同一入口，选项都跟在 selector 后。状态与配置默认目录按卡片隔离。运行时发行目录包含唯一可执行文件 `kk-cli`、`ide-extension/` 与受管 code-server 运行时。Standalone service installer 以已绑定 UUID 管理服务、程序发行目录与更新。

## 卡片配置字段与校验

Studio 保存的完整卡片配置：

```json
{
  "name": "archlinux",
  "note": "日常开发环境",
  "daemonConfig": {
    "bashExecutable": null,
    "lsp": {
      "servers": {
        "jdtls": {
          "command": ["~/.local/share/nvim/mason/bin/jdtls"],
          "extensions": [".java"],
          "rootMarkers": ["pom.xml"],
          "firstMatchMarkers": [".git"]
        }
      }
    },
    "proxyUrl": "http://127.0.0.1:7890"
  },
  "version": "12"
}
```

服务端、安装脚本、本地 JSON 与控制协议使用同一份严格配置契约，未知字段、错误类型与越界值都会被
拒绝，错误只报告字段路径与规则、不回显输入值：

- Studio origin 由 `kk-cli daemon bind --studio <origin> --env <uuid>` 写入本地绑定卡片，是该 Daemon 唯一的连接 origin；它不属于 `daemonConfig`，配置同步也不携带它。Daemon 由绑定 origin 派生连接入口 `ws(s)://<authority>/ws/daemon?environmentId=<UUID>`；query 中的环境 ID只是只读路由提示，不携带认证 header。Daemon 使用卡片固定的 Studio Noise IK 公钥，在加密 Mux `AUTH` 中发送 `REGISTER(environmentId: UUID, daemonInstanceId: UUID, token)`；接受注册的 `AUTH_ACK` 携带新生成的 route generation UUID。随后单条 WebSocket 连接承载一个 Protobuf `control` 流和 IDE Mux 流，资源预签名 PUT 仍由 Daemon 直接请求对象存储。
- `bashExecutable` 可选；空值保存为 `null`，表示使用宿主 PATH 中的 `bash`。非空值必须单行：不能是空白、
  含控制字符、带首尾空白或超过 4096 字符；Daemon 应用配置时确认它能解析为可执行文件，解析失败上报 `VALIDATION_FAILED`。
  Daemon 只用自身 PATH 解析这个 Bash；命令仍每次以该 Bash 的非交互登录 shell（`bash -lc`）执行。
  启动和每次应用配置时，Daemon 还会用该 Bash 运行登录 shell 采样一次登录环境，LSP 可执行文件发现、
  `read` header 的 `lsp:` 支持判定与语言服务器进程都用这份快照。启动时采样失败只在 Daemon 本地日志记录
  原因，Daemon 照常启动，但 LSP 保持不可用，直到一次配置应用成功重新采样；应用配置时采样失败会让这次应用
  失败，Studio 把卡片显示为应用失败（`VALIDATION_FAILED`），原因只写本地日志，Daemon 继续使用此前已应用的
  快照。两种情况下都只按采样结果查找，不回退到 Daemon 自身环境。要让工具可见，请在 Daemon 运行用户实际
  加载的登录配置（如 `~/.bash_profile` 或 `~/.profile`）中设置 PATH。修改登录配置后，下一次命令会重新加载
  它；重新保存卡片或重启 Daemon 会刷新 LSP 使用的快照。
- `lsp` 可选；整个字段省略或 `null` 表示禁用 LSP。一旦声明就必须至少有一个 server，空表非法。server id 匹配
  `[A-Za-z0-9_.-]+` 且至多 256 字符。每个 server 的 `command` 与 `extensions` 都必须是非空字符串数组；每个后缀须带前导点且不含路径分隔符；
  每个列表项至多 4096 字符。Studio 卡片、控制协议与 Daemon 在输入边界统一校验。`rootMarkers` / `firstMatchMarkers` 可选，
  若给出则是项目相对路径、不得为绝对路径或含 `..`。**未声明的字段一律拒绝**。
- `proxyUrl` 可选；`null` 表示该 Daemon 的自身请求明确直连。非空只接受无认证的
  `http://host:port`，拒绝 userinfo、query、fragment 和非根 path，规范化后至多 2048 字符。
- `localAgent.maxConcurrentSessions` 可选；必须是 1–128 的整数，未设置时 Daemon 使用默认值 4。Studio 表单、持久化校验与 Daemon 协议校验采用相同范围。
  LocalAgent 探测、启动和压缩均由 OAR 查找本机 CLI，使用在已应用的 Bash 登录 `PATH` 前加上 `kk-cli` 所在目录得到的查找路径。
  将 CLI 目录加入 Daemon 运行用户的 Bash 登录配置后，重新保存卡片或重启 Daemon 即可刷新后续操作的查找路径，无需修改 Daemon 服务的 `PATH`。
- 卡片能保存的配置一定能下发：卡片校验与控制协议出站校验使用同一组字段上限，且都拒绝不成对的代理项；整份配置还需装进一条
  `ENVIRONMENT_CONFIG`（消息上限 16 MiB，并按成帧长度计入出站队列预算），超出显式拒绝保存。万一下发仍被协议拒绝，
  控制连接只记录字段路径与规则后重连，日志不回显配置值。
- `note` 是卡片备注，最多 512 字符，trim 后单行、不含控制字符；空值保存为 `null`。
- 目标 OS 是生成安装命令的参数，不是卡片运行配置；实际 OS 与架构来自 READY。

安装 UI 不读取长期 token，只请求一次性绑定码：

| 入口 | 契约 |
| --- | --- |
| `PUT /api/platform/environments/{id}` | `{expectedVersion, note, daemonConfig}` 整体替换可编辑属性；无 `name` 字段。每次显式保存都会推进版本，即使内容相同；版本不匹配返回冲突 |
| `POST /api/platform/environments/{id}/bind-codes` | `{expectedVersion}`；返回 `{code, expiresAt}`，不改变环境版本或配置 |
| `POST /api/daemon/bind` | `{environmentId, bindCode}`；一次性兑换并签发新的 Daemon 凭据，失败统一为 `401 BIND_CODE_INVALID` |
| `GET /api/platform/environments/{id}/install-script?os=...` | 只按 OS 返回不含凭据的 UTF-8 纯文本指引，打印 `kk-cli daemon bind --studio <origin> --env <uuid>` |
| `GET /api/platform/environments/{id}/uninstall-script?os=...` | 返回只定位本卡片的卸载脚本，不含配置或凭据 |
| `POST /api/platform/environments/{id}/archive` | `{expectedVersion}`；归档卡片并返回 `archivedAt` |
| `GET /api/platform/environments/{id}/runtime` | 返回当前 owner 的运行快照；CONNECTING 期间也可读取已上报的配置错误 |
| `GET /api/platform/environments/{id}/events` | 最近 200 条以内的连接与运行事件 |

脚本响应与绑定码响应均禁止缓存，并阻止浏览器按附件内容嗅探。绑定码是 256 bit 安全随机值，服务端只保存
SHA-256 摘要与数据库时间下的 5 分钟有效期。每个环境最多保留一张待兑换绑定码，新签发立即替换旧码；
过期、篡改、错环境或已兑换的绑定码均不可使用。安装脚本只显示绑定命令，不签发或泄露绑定码、配置和 token。
归档在同一事务中作废 token 与绑定码并删除共享关联；事务提交后断开连接并发布 `environment_archived`
（payload 为裸 Environment UUID）。普通 Environment 写入继续通过 `environment_changed` 发布裸 UUID。

### 配置同步

Environment 是个人 Config Sync 中可选的可移植资产。其 YAML 条目只携带卡片显示名、可选备注与普通 `daemonConfig`：

```yaml
format: kk-studio-user-config-v1
environments:
  - name: env
    note: 日常开发环境
    daemonConfig:
      bashExecutable: /bin/bash
      lsp:
        servers:
          jdtls:
            command: ["~/.local/share/nvim/mason/bin/jdtls"]
            extensions: [".java"]
            rootMarkers: ["pom.xml"]
            firstMatchMarkers: [".git"]
```

配置同步不携带卡片 UUID、注册令牌摘要、连接身份或绑定的 Studio origin，也会移除 MCP server 的 `env` 和 `headers`。导入在当前用户命名空间按 name 新建；同名卡片是冲突，只有在明确确认冲突后才保留目标现有卡片，不会覆盖或接管其身份。新建卡片在目标实例获得自己的本地身份，Daemon 需通过正常绑定流程取得新凭据并确定连接 origin。文件省略 `note` 即清空新卡片备注；`daemonConfig` 必须完整并通过同一 codec 的结构、长度、命令数组与根标记校验，非法配置在预检查阶段硬拒绝。

## 可选 LSP

**LSP 客户端已内置在 Daemon 中**。服务器由你在卡片的 `daemonConfig.lsp` 中以内联 JSON 声明；不启用时保存为 `null`，LSP 查询返回明确的
不可用错误，但文件、命令、检索仍可使用。没有独立的 `lsp.json` 或文件路径配置项。修改 LSP 声明后
新调用使用新 generation，在途调用按既有生命周期收敛。

Daemon CLI 提供固定 TypeScript profile（仅已验证的 Linux/amd64），安装材料与 IDE、Environment 的运行会话分离。先确认可用版本并选用当前用户可写的绝对目录：

```bash
/path/to/kk-cli --lsp-profiles
/path/to/kk-cli --install-lsp typescript-language-server-4.3.4_typescript-5.8.3 "$HOME/.local/share/kk-studio/lsp"
/path/to/kk-cli --lsp-config typescript-language-server-4.3.4_typescript-5.8.3 "$HOME/.local/share/kk-studio/lsp"
```

安装需要 Node.js 18+、npm 和网络访问；包版本来自随 Daemon 固定的 lockfile，npm 不运行安装脚本。
`--install-lsp` 与 `--lsp-config` 不读取卡片配置，各自在调用时用默认 Bash 采样一次当前用户的登录环境，
并用其中的 PATH 查找 npm 与 Node.js，因此 Node.js 和 npm 需放在该用户登录时实际生效的配置里。安装目录由
调用者提供，已存在材料不会覆盖。npm 子进程以这份登录环境为基线，改用临时的 HOME、XDG、缓存与用户 npm
配置，不修改其他进程环境或全局环境变量。最后一条命令输出可复制到 `daemonConfig.lsp` 的 `servers` 节点中的配置段。若你已用其他方式安装服务器，也可以继续直接声明其命令。

对应 `servers`：

```json
{
  "servers": {
    "typescript": {
      "command": ["typescript-language-server", "--stdio"],
      "extensions": [".ts", ".tsx", ".js", ".jsx"],
      "rootMarkers": ["tsconfig.json"],
      "firstMatchMarkers": ["package.json"]
    }
  }
}
```

Neovim 用户常经 Mason 管理语言服务器，可直接引用其安装路径。`command` 首元素支持 `~/`、`$HOME/`
和 `${HOME}/` 前缀，均按 Bash 登录环境中的 HOME 解析；后续参数保持字面值，不解析变量。
不带路径的命令名按同一登录环境中的 PATH 查找（Windows 同时使用 PATHEXT）。应用配置时验证首元素能解析
到可执行文件，找不到上报 `VALIDATION_FAILED`；被接受的运行配置保留原始命令，
`~/`、`$HOME/` 和 `${HOME}/` 不会被替换：

```json
{
  "servers": {
    "jdtls": {
      "command": ["~/.local/share/nvim/mason/bin/jdtls"],
      "extensions": [".java"],
      "rootMarkers": ["pom.xml"],
      "firstMatchMarkers": [".git"]
    }
  }
}
```

`command` 是程序与参数数组，不是 shell 字符串。它必须能在 Daemon 采样的登录环境中解析，查找不回退到
Daemon 自身环境。启动语言服务器时，采样到的变量覆盖 Daemon 环境中的同名变量，其他变量保持继承。修改登录配置后，重新保存卡片或重启 Daemon 可刷新这份快照。
首元素直接写成绝对路径仍然最稳妥。Windows 若使用 npm 的 `.cmd` 入口，最稳妥的是直接
配置 Node 绝对路径和已安装服务器的 JS 入口：

```json
{
  "servers": {
    "typescript": {
      "command": ["C:/Program Files/nodejs/node.exe", "C:/tools/lsp/node_modules/typescript-language-server/lib/cli.mjs", "--stdio"],
      "extensions": [".ts", ".tsx", ".js", ".jsx"],
      "rootMarkers": ["tsconfig.json"],
      "firstMatchMarkers": ["package.json"]
    }
  }
}
```

`extensions` 带前导点，匹配不区分大小写。Daemon 只按文件后缀选择服务器，同一后缀由先声明的服务器负责；
空的 `extensions` 不会按 `rootMarkers` 选中服务器，而且 Daemon 加载配置时就拒绝空数组。项目根从目标文件向上查找：优先最靠上的 `rootMarkers` 命中，
其次最近的 `firstMatchMarkers`，否则用文件父目录；不越过最近的 `.git` 目录或 gitfile。这两组 marker 只定位项目根。
服务器在该项目根启动；文件 `path` 必须为绝对路径，不用 `workdir` 解析。

程序基名识别为 jdtls 后才提供 `java/classFileContents`，`jdt://` 反编译不能在其它服务器上使用。
客户端连接按项目复用，调用超时或取消只取消请求并发送 `$/cancelRequest`，不杀掉其它调用共享的
服务器；初始化失败不重试，进程范围与清理行为见[内置工具与异步委派](../modules/builtin-tools.md#lsp-生命周期)。

## 网络代理

代理是**卡片级**配置：`daemonConfig.proxyUrl` 只作用于该 Daemon 自身的请求，不共享给 Backend，
也不共享给同用户的其它卡片。

- Daemon 的 S3 上传、在线更新下载、控制 WS/WSS 和 HTTP MCP 请求都使用当前已应用的卡片代理；
  `null` 表示明确直连，不继承宿主代理。切换代理后，新发起的 HTTP MCP 请求立即使用新策略，
  已开始的响应可在原连接上读完。
- 代理地址仅接受无认证的 `http://host:port`；不支持 SOCKS、代理认证、TLS 到代理、绕过列表或自动
  系统代理探测。控制连接与普通请求使用同一条策略，没有隐式直连回退。
- Bash、LSP、code-server 与 IDE 终端等用户进程保留真实继承或调用方显式配置的环境，**不注入卡片
  代理**。`withLoopbackResponse` 是 code-server/IDE bridge 的专用直连通道。
- 人工安装/覆盖使用的下载命令继承执行时的宿主代理环境；在线更新的独立作业只构造本次下载所需的
  大小写代理变量，值为当前卡片代理，`null` 时显式直连，不改 `process.env` 或通用进程监督器。
- 修改并保存 `proxyUrl` 后，Daemon 完成快照切换即按新代理主动重连；旧连接上已受理的执行继续收敛。更换 Studio 地址不是配置编辑：停止 Daemon 后重新签发绑定码，并运行 `kk-cli daemon bind --studio <new-origin> --env <uuid>`。代理或地址错误可能使执行端失联，此时只能恢复原网络可达性后接收修正，或按上述方式修正代理/重新绑定；没有隐式直连回退、自动恢复旧配置或额外救援连接。

Backend 自身的模型、插件与 S3 SDK 请求由 Studio 的**系统设置 → 网络**（`backendNetwork`）
单独治理，和卡片代理互不覆盖。透明 VPN/TUN 的底层路由由宿主网络栈决定。

## 验证与 READY

安装器默认最多等待 30 秒，再检查运行状态持续保持 3 秒。它验证的是服务或任务存活，**不是 gateway
注册成功**，也不代表最新配置已经应用。Linux/macOS 用 `status` 或系统命令检查主机侧状态：

| 平台 | 主机侧检查 | 日志 |
| --- | --- | --- |
| Linux | `systemctl --user is-active <card-service>` | `journalctl --user -u <card-service> -n 50 --no-pager` |
| macOS | `launchctl print gui/$(id -u)/fun.fengwk.kkstudio.kk-cli.<UUID>` | `~/.kk-studio/environments/<UUID>/daemon.stdout.log` 与 `.stderr.log` |
| Windows | `install.ps1 status -Env <UUID>` 或 Task Scheduler | Task Scheduler **不捕获 stdout/stderr** |

`status` 只读，不启动服务。退出码 `0`：Linux active、macOS loaded、Windows Running；`1`：未安装
或不是受管安装；`3`：已有受管安装但未达到上述状态（macOS loaded 甚至不保证进程仍存活）。

**注册是否成功必须在 Studio 的 Environment 页面确认 `READY`**。Daemon 在收到并应用当前完整卡片
配置后才发送 READY。若当前进程尚无可应用配置、或候选校验
失败，连接保持 CONNECTING，Daemon 仍可通过同一连接上报配置错误并等待修正；未 READY 时不接受能力
调用或 IDE 命令。同一连接重复收到 SETTINGS 不改变 READY 状态；已应用配置的同版本内容仍不可漂移。

若 Studio 在注册时永久拒绝（`UNAUTHORIZED`），Daemon 即使此前已达到 READY 也会停止。`kk-cli daemon start` 在 stderr 说明原因与处置，并以状态 `0` 退出；服务停止且不会自动重启。请核对卡片绑定与 Daemon 协议版本，重新绑定或升级后手动启动服务。注册暂不可用（`UNAVAILABLE`）时，Daemon 保留原凭据，在当前进程内按退避重连。

运行状态快照中的每次内容变化都会推进 revision，Studio 对同 revision 的快照要求内容完全一致。确定在派发前拒绝的调用会先记录调用身份，再发送可重放的 FAILED 与真实未启动的 EXECUTION_EXITED 证明。Studio 仅在 listener 成功接受该退出事实后发送 `EXECUTION_EXIT_ACK`；ACK 确认的是退出事实已可靠接收，不表示工具结果已被消费。Daemon 只有终态、真实退出事实和 ACK 均已持久记录后才回收调用记录；未 ACK 的退出事实会在 READY 后重放。Studio 重启或本地跟踪淘汰后，仅当持久账本存在同环境、REMOTE 且状态为 REMOTE_ACKNOWLEDGED 的退出凭证时才补发 ACK；没有该凭证的未知调用不会被确认，已登记的不同 Daemon 代次也不能绕过实例围栏。调用记录上限为 1024 项，未确认记录不会被驱逐，容量耗尽时新调用暂不准入，待事实确认并回收后恢复。READY 前收到 RECOVER 时 Daemon 返回连接级错误并关闭连接，调用方可在重连 READY 后重新恢复；真正未知的调用仍以不确定结果处理，不会伪造未执行证明。

连接状态与配置状态是两件事，页面分开显示：

| 条件 | 展示 |
| --- | --- |
| 当前实例 `appliedVersion` = 卡片 `version` | 已应用 |
| 已发送新版本、尚未完成 | 待应用 |
| 当前配置错误的 `version` = 卡片 `version` | 应用失败，显示字段与规则 |
| 离线且无当前快照 | 待连接 |
| 当前 `appliedVersion` 小于卡片 `version` | 待应用 |

## 管理身份与冲突处理

安装器只管理**当前用户、当前卡片**且带所有权标记的服务定义：

| 平台 | 所有权检查 |
| --- | --- |
| Linux | unit 首行必须是 `# Managed by scripts/daemon/install.sh`，且 ExecStart 调用本卡片的 `kk-cli daemon start <uuid>` |
| macOS | plist 第二行必须是 `<!-- Managed by scripts/daemon/install.sh -->`，且参数指向本卡片路径 |
| Windows | 任务 Description 必须精确等于 `Managed by scripts/daemon/install.ps1; ownerSid=<当前 SID>; environmentId=<UUID>` |

检查顺序在下载与写入之前。同名服务存在但标记不匹配、定义是符号链接/非普通文件、属主不是当前
用户、定义引用了其它卡片的程序或配置时，安装或卸载会拒绝并报告原因、服务定义路径或任务名，以及
一条检查命令。安装器**不会删除未知程序发行目录或数据，也不会伪造所有权标记**；标记只用于识别管理
归属，不能通过手工补标记授权接管。

每张卡片独立受管，同一 OS 用户可安装多张卡片；它们各自继承启动用户的文件与命令权限，没有文件系统
沙箱。只把 Environment 开放给可信的 Studio 用户和 Agent；`process.exec` 的 `workdir` 是调用目录，
不是权限边界，HOME 也不是默认工作目录。

## 修改配置、轮换 token 与更新

**编辑 Daemon 设置不需要重装。** 在卡片配置中修改 Bash、LSP 或代理后保存，Studio 推进版本并
通知当前 owner；Daemon 读取完整快照、准备新网络/LSP generation、原子写入本地缓存并同步切换运行
快照。代理更新应用后会主动重连；Studio origin 不在卡片配置内，切换地址需停止 Daemon 并重新绑定。配置身份按 URL、后缀大小写与 marker 分隔符的规范化值比较，命令文本、声明顺序与重复项仍参与身份判定；
缓存回读与 READY 重发采用相同规则，已接受版本不能改写实质内容。仅版本推进而内容相同的保存只更新确认版本，
不重建客户端或 LSP。配置错误时已有可用快照继续运行，新版本报错并等待下一次保存或重连。

重新绑定会立即使旧令牌的下次握手失效。需要在 Studio 为该环境签发新绑定码，并在目标主机执行
`kk-cli daemon bind --studio <origin> --env <uuid>`；Daemon 连接准入前读取本地注册凭据。

### 受管在线更新

已受管的安装可以从 Web 直接触发一次**二进制在线更新**，无需重新复制安装命令：

| 入口 | 契约 |
| --- | --- |
| `POST /api/platform/environments/{id}/update-daemon` | 发起一次受管更新；目标版本由运行中 Platform 的打包版本决定。响应 `{runtimeStatus, commandStatus}`，`commandStatus` 为 `CURRENT`（已是目标版本）、`IN_PROGRESS`（同一目标已在更新）或 `SENT_UNCONFIRMED`（命令已进入发送队列，Daemon 尚未确认）。目标不可用、已有更新在途或存在在途调用/工作时以冲突拒绝 |
| `GET /api/platform/environments/{id}/runtime` | 只读当前 owner 的运行快照 `{daemonVersion, update, configuration}`；`update` 只在正在更新时存在（否则显式 null），包含 `targetVersion`、`downloadedBytes` 与可空 `totalBytes`；`configuration` 包含 `appliedVersion`、`proxyUrl` 与可空 `error` |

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
- 更新下载使用当前卡片代理（`null` 时显式直连），不读写新的配置与 token；卡片热更新在下载期间照常
  处理，最终发布时安装器重新读取最新缓存并用新程序复检，不会被准备阶段的旧快照覆盖。
- 阶段回执只有 `ACCEPTED`、`PREPARED`（下载、校验与磁盘配置预检通过，可交给 OS 更新器）与
  `FAILED`，回执本身不表达成功。**最终成功只由更新后 Daemon 以目标版本重新 READY 确认**；
  重连后 Daemon 重发仍有效的回执。
- 持久诊断只有卡片目录的 `last-operation.json`（固定字段、≤4 KiB，匹配本次 `operationId`）；作业
  目录与安装器、归档、runner、ready/permit 标记在完成或失败后由独立作业清理，不保留
  `updates/<operationId>-*`、`install.log` 或历史目录。服务仍在运行时安装失败会发送安全的失败回执；
  旧 Daemon 已退出时不承诺通过控制通道回报，卡片会离线，本地保留最近结果。
- 受管在线更新通过已认证的控制连接下发；不能使用受管更新时，可在宿主手动更新。

### 手动更新

受管安装无法从 Web 更新时，在宿主上使用相应平台的安装器和明确的目标版本运行 `update`。安装器先校验归档并检查现有卡片，再停服务、替换发行目录并重启；不写入新配置或 token，也不删除技能和用户数据。重新 `READY` 后可继续使用。重启会中断在途工具调用，已经发生的命令副作用不回滚。

## 本地 IDE 草稿恢复

自动到期只在能取回备份时才回收 dirty 视图（规则见 [IDE 回收与撤权](../modules/ide.md#回收与撤权)），因此 Daemon 提供本地命令来查看、取回和归档已持久化的草稿。不读取卡片配置与 token，也不向终端打印草稿文本。`list` 与 `export` 不改变恢复记录；只有离线 `archive` 可以释放配额。导出和归档仅支持 Linux/macOS，副本权限为 0600；Windows 可以列出记录，但不自动回收 dirty 视图，而是延迟清理并保留现场。

`--data-dir` 指向该卡片的绝对状态目录，恢复记录位于 `ide/recovery/<viewId>.json`，其前一代记录位于 `ide/recovery/.<viewId>.prior`：

```bash
/path/to/kk-cli ide-recovery list --data-dir <absolute-data-dir>
/path/to/kk-cli ide-recovery export <viewId> <new-absolute-output-json> --data-dir <absolute-data-dir>
/path/to/kk-cli ide-recovery export <viewId>.prior <new-absolute-output-json> --data-dir <absolute-data-dir>
```

`list` 输出 JSON，只含每个记录的 `viewId`、`createdAt`、`complete`、普通文件的 `bytes`（磁盘上 JSON 的字节数）与去敏的 `problem`；同一视图的 prior 记录额外带 `prior: true`，并与对应的 canonical 记录相邻排列。读取或校验失败的记录以带 `problem` 的条目出现，不让整个列表失败。`export` 先用同一读取器校验记录，再写入一个必须不存在的绝对路径文件，从不覆盖已有文件、不写入恢复目录内部，失败时不留下残片；输出行报告 `complete` 或 `incomplete`，以及导出的是 canonical 还是 prior 记录。

导出的 JSON 包含备份元数据，以及每个草稿的绝对文件路径与未保存的文本。需要你自行与工作区当前内容对比后再决定如何落盘。浏览器与 Studio 没有按任意路径恢复或覆盖工作区的入口，恢复不会代你应用改动。

### 离线归档并释放恢复配额

当配额不足或需要处理残留的 prior 时，先用 `list` 查看各条记录的 `bytes`。独立存储的 canonical 和 prior 都占配额；如果两个名字是同一文件的硬链接，不要把 `bytes` 相加当作实际占用。若要比较草稿，可以在 Daemon 运行时分别 `export`，再决定哪条记录应移出恢复目录。

先保存仍打开的视图中的修改，并停止 Daemon（见[前台诊断](#前台诊断)）。在恢复目录之外准备一个由自己控制的目录，指定一个尚不存在的绝对路径：

```bash
/path/to/kk-cli ide-recovery archive '<viewId>[.prior]' <new-absolute-output-json> --data-dir <absolute-data-dir>
```

使用 `<viewId>` 选择 canonical，或用 `<viewId>.prior` 选择 prior；即使 canonical 不存在，也可以单独归档 prior。`archive` 使用 Daemon 的数据目录锁，服务仍在运行或已有归档在执行时会拒绝操作。它先校验记录、写入私有副本并同步文件和目标父目录，成功后才移除指定源记录，不会替你选择、合并或批量清理。目标冲突或复制失败不会删除源；如果提示副本已保留但源清理失败，请保留该副本，并用 `list` 确认源是否仍在。确认剩余记录符合预期后再启动 Daemon。

## 卸载与数据保留

`uninstall` 停止服务并移除本卡片的受管服务定义、程序发行目录和对应 PATH 入口。**默认保留**绑定文件、`ide/`、日志与其它用户数据；Studio 生成的卸载命令采用此模式。在 Linux 上，服务退出并释放运行锁后，安装器先禁用自动启动，再删除定义和程序；禁用失败时可以修正后重试。

如确认不再需要本机卡片数据，在卸载时显式传入 `--delete-card-data`（Unix）或 `-DeleteCardData`（Windows）。安装器只清理该 UUID 的卡片目录，保留锁文件和 `last-operation.json`；此操作需要现有的受管程序来取得操作锁，不会清理其他卡片。

卸载是幂等的：服务定义已经缺失但程序仍残留时继续清理程序；两者都不存在时报告未安装并保留数据。
在 Linux 上，缺少受管服务定义时不尝试清理残留的启用链接。卸载不删除 Studio Environment 记录；
彻底删除前先评估历史引用，并按需手动清理。
Unix 若只剩 `.work/previous-lib` 而 `lib/` 缺失，先按上文重试更新恢复程序，再卸载。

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
| install | `install` | `install` | 使用已绑定卡片 UUID 与显式发行版本 |
| update | `update` | `update` | 必填卡片 UUID 与目标版本；不接收配置或 token |
| status | `status` | `status` | 只读；退出码 0/1/3 见上 |
| uninstall | `uninstall` | `uninstall` | 移除受管服务与发行目录，保留私有卡片和用户数据 |
| help | `help` | `help` | 输出用法 |

安装器按卡片 UUID 选择目标；`status` 只读。绑定信息由 `kk-cli daemon bind` 写入卡片，安装器不接收单独的配置或 token 文件。

| 现象 | 处理 |
| --- | --- |
| 绑定失败 | 绑定码已过期、被替换、使用过或不匹配；回到 Studio 为当前 Environment 所有者重新签发绑定码 |
| 卡片未找到或 selector 重名 | 使用该卡片 UUID 作为 `kk-cli daemon start` 或安装器的目标；名称重名时不要用名称 selector |
| 卡片绑定信息无效 | 确认目标 Environment UUID 与 Studio origin 后，重新签发绑定码并执行绑定；正在运行的卡片须先停止 |
| GitHub 下载或 SHA 校验失败 | 检查网络、宿主代理与 release 是否含成对资产；不要跳过校验，现有受管安装保持不动 |
| `unmanaged unit` / `unmanaged plist` / `unmanaged Scheduled Task` | 按[管理身份与冲突处理](#管理身份与冲突处理)确认归属，检查、导出、停止并移开非受管定义；不要伪造所有权标记 |
| `该环境的另一个安装操作正在执行` | 同一卡片已有 install/update/uninstall 持锁；等待其结束，不要删除锁文件 |
| `服务停止后仍持有运行锁` | 目标进程未在窗口内退出；检查进程与日志后重试，不放宽检查、不强行删锁 |
| 卡片文件权限失败 | Unix 确认卡片目录与文件属主权限；Windows 检查当前用户 ACL。不要手工放宽私有卡片权限 |
| `服务启动失败` / `start-limit-hit` | 查看服务状态与本次启动日志，先处理退出原因；重新运行安装器会清除旧失败计数，无需放宽启动限流 |
| 服务存活但未 READY | 核对绑定的 Studio origin、token、网络与代理；Linux 看 journal，macOS 看卡片日志，Windows 用前台复现 |
| 配置状态显示“应用失败” | 按错误中的字段与规则修正卡片配置后重新保存；恢复网络可达性不能替代配置修正 |
| LSP 显示未安装或查询失败 | 检查卡片 `lsp` JSON、登录环境中的程序路径（改登录配置后重新保存卡片或重启 Daemon）、服务器依赖与项目根；read header 的 supported 只证明配置/程序发现，不证明服务器能初始化 |
| WebSocket close code 1010 | 终止浏览器侧 WebSocket（`/ws/client` 与 IDE 视图）的代理层启用 `permessage-deflate`（Daemon 与 Studio 之间的 WSS 不协商压缩扩展） |

Unix 安装失败先按输出的阶段和下一步处理。服务状态和日志可能含敏感信息，分享前请去除 token、安装
code 与带凭据的 URL；不要开启 shell 调试回显。

### 前台诊断

先停止受管服务，避免实例锁冲突，再以前台方式运行同一 Daemon 入口；`Ctrl-C` 结束：

```sh
kk-cli daemon start <name|uuid>
# 使用替代卡片根时
kk-cli daemon start <name|uuid> --card-root <path>
# 指定非默认运行时发行目录时，runtime-dir 跟在 selector 后
kk-cli daemon start <name|uuid> --runtime-dir <path>
```

`kk-cli --help` 显示顶层命令；`kk-cli daemon --help` 列出 `bind`、`start` 与 `check` 用法。`--card-root <absolute-dir>` 可用于这三个 daemon 子命令，`--runtime-dir <absolute-dir>` 仅用于 `start`，且须跟在 name/UUID selector 后。Studio 同步代理、Bash 与 LSP 配置，不提供 `daemon start` 的配置选项或环境变量覆盖。LSP 安装辅助命令与 `ide-recovery list|export|archive` 是顶层 helper（见[可选 LSP](#可选-lsp)与[本地 IDE 草稿恢复](#本地-ide-草稿恢复)）。心跳、重连与最大退避没有公开开关；工具执行超时由调用方提供。

Agent 执行期间，`kk-cli mcp call` 可在 Daemon 与 Studio 失联后的 15 秒授权宽限内调用宿主工具；因授权过期在发送前被拒时，CLI 报告未执行。若调用已发出后断连而无法确认结果，CLI 报告未知且不自动重试。`kk-cli env exec` 若收到目标已终止的确认但没有退出码，会报告已终止并附操作 ID。命令与授权细节见 [Daemon 模块](../modules/daemon.md#kk-cli-卡片与执行期入口)。

上级：[系统设计](../system-design.md)。协议与执行实现：[Environment Daemon](../modules/daemon.md)、
[Harness Environment](../modules/harness-environment.md)。容器内运行见
[部署与运行](deployment.md)，开发验证见[开发与测试](development-and-testing.md)。
