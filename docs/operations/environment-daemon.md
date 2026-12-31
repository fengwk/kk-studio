# Environment Daemon 安装与运行

要让 Studio 在哪台机器上操作文件、执行命令，就把 Environment Daemon 安装在哪台机器上。浏览器所在的管理终端、运行 Studio 的服务器和这台主机可以是三台不同的机器。

| 在哪里 | 做什么 |
| --- | --- |
| 管理终端的 Studio 页面 | [创建卡片、复制命令](#web-一键安装步骤)、观察连接、触发[在线更新](#受管在线更新) |
| 目标主机的服务账号终端 | 核对[平台要求](#前置条件与平台)，执行安装、[诊断](#前台诊断与常见错误)、[手动更新](#手动更新)与[卸载](#卸载服务与删除环境卡片) |
| 该环境内正在执行的 Agent 回合 | 使用 `kk-cli lsp` 管理和查询[语言服务器](#可选-lsp)，普通终端没有执行句柄 |

**先选好服务账号。** 文件操作、命令、检索、语言服务器（LSP）、Local Agent 与受管 IDE 都使用该账号的系统权限，Daemon 不提供文件系统沙箱。

**一张 Environment 卡片对应一套独立安装。** 宿主机使用复合选择器 `<deploymentId>.<environmentId>`：左侧是小写规范部署 UUID，右侧是无前导零的正十进制 int64 环境 ID。选择器用于定位卡片目录、运行锁与 OS 常驻服务，不是凭据。Studio API 的环境 ID 则只用右侧数字字符串。安装、更新、绑定与卸载由同一 OS 账号下的 `~/.kk-studio/environments/install.lock` 串行保护。

安装 Daemon 本身无需 Go、Node、JDK 或 Git；归档自带 `kk-cli`、受管 code-server（含 Node 24）、LocalAgent bridge 与 IDE 扩展。按需使用的原生 CLI 和语言服务器可能有额外依赖。

```mermaid
---
title: 主机绑定
---
flowchart TD
  Card["Studio 签发绑定码"] --> Cmd["目标机运行安装命令"]
  Cmd --> DL["下载归档并校验 SHA256"]
  DL --> Kind{"已有卡片目录？"}
  Kind -->|否| New["绑定建目录后<br>安装器取锁"]
  Kind -->|是| Bind["安装器取锁后<br>停服并重新绑定"]
  New --> Start["发布程序 · 启动 OS 服务"]
  Bind --> Start
  Start --> Verify["健康验证 · READY · 释放锁"]
```

新卡和已有卡的区别在于谁先取锁：新卡由绑定命令自行取锁建目录，已有卡由安装器持锁停服，绑定命令通过 `--install-lock-held` 复用锁。

## 跨协议版本升级

安装时选择与 Studio 匹配的 Daemon 发行版，当前注册控制协议版本为 `2`。

- 控制协议不匹配时，Studio 在注册阶段返回 `UNAUTHORIZED`，Daemon 向 stderr 打印停止说明后以退出码 `0` 主动退出（不自动重连，也无法走在线更新），防止 systemd / launchd 无限重启。
- 处理方式：在目标主机执行[手动更新](#手动更新)到匹配版本的 `kk-cli`；若需换绑或重装，直接从环境卡片复制安装命令按[重装与更换 Studio 地址](#重装与更换-studio-地址)执行，随后用 `--version` 与卡片 `READY` 状态确认恢复。

### 运维侧连接与版本要点

- **P2P 与仅中继**：跨主机直连需目标机允许入站 UDP 并在系统网络设置配置 STUN（可选固定 UDP 端口便于防火墙放行）；共享环境所有者可在卡片开启 `relayOnly` 禁止非 owner 建立 P2P。
- **前端版本刷新**：浏览器连 `/ws/client?build=<version>` 发现版本落后时，Studio 以 `4000 STUDIO_VERSION_CHANGED` 关闭并提示刷新页面，**只需刷新浏览器，无需重装 Daemon**。
- **`TARGET_CHANGED`**：目标实例已变化，本次开流被拒。若此前已发起操作，须向原实例核对回执，不能据此认定操作未执行。确认未启动后再等新实例 `READY` 并重新发起。

## 前置条件与平台

**先核对发行版本。** 一键安装按运行中的 Studio 构建版本，从 `raw.githubusercontent.com` 获取 `v<version>` 标签下的安装脚本，再从 [GitHub Releases](https://github.com/fengwk/kk-studio/releases) 下载同版平台归档 `kk-cli-v<version>-<os>-<arch>.tar.gz` 和对应的 `.tar.gz.sha256` 校验文件。源码能启动、镜像已发布或已有标签，都不代表这些文件已可用。

如果该版本尚未[正式发布](deployment.md#发布产物与凭据边界)，请等待发布，或在隔离的新栈使用已有完整发行包的对应版本源码。不要改安装命令去取其他版本，也不要让旧版应用连接新版数据库。

官方归档支持 Linux 和 macOS 的 amd64、arm64，以及 Windows 的 amd64。解包 `.tar.gz` 需要 `tar`（Windows 为 `tar.exe`）。主机须提供 **Bash** 与平台服务管理器，并能直接或经代理访问 Studio 与 GitHub（下载官方安装器与 Release 归档）。

| 平台 | 额外要求 | 每张卡片的常驻服务与管理标记 |
| --- | --- | --- |
| **Linux** | `systemctl --user`、`curl`、`sha256sum` 或 `shasum` | `kk-cli-<selector>.service`（经 `managed-launcher.sh`，systemd 在 300 秒窗口内最多允许 5 次启动尝试；首行 `# Managed by scripts/daemon/install.sh`）；注销后保持运行需管理员执行 `loginctl enable-linger <用户>` |
| **macOS** | 图形登录会话域 `gui/$(id -u)`、`curl`、`sha256sum` 或 `shasum` | `fun.fengwk.kkstudio.kk-cli.<selector>` LaunchAgent（经 `managed-launcher.sh`；第二行 `<!-- Managed by scripts/daemon/install.sh -->`；日志写入 `daemon.stdout.log` / `daemon.stderr.log`） |
| **Windows 10/11** | PowerShell 5.1/7、ScheduledTasks、可用 Bash（如 Git Bash） | `kk-cli-<SID>-<selector>` 当前用户 AtLogOn 计划任务（非 Windows Service，不捕获 stdout/stderr）和 `kk-cli-upgrade-recovery-<SID>-<selector>` 恢复任务；主任务 Description 为 `Managed by scripts/daemon/install.ps1; ownerSid=<SID>; selector=<selector>` |

### 同一台机器接入多套 Studio

按部署身份和卡片计数，不按浏览器地址、Server 节点或协作空间数量计数。

- **同一集群的多个节点**共享部署身份，同一卡片只装一次。所有者直接共享给多个用户也不必重复安装。共享前检查服务账号、宿主 MCP、技能包和会话变量：使用者能在该账号权限内执行命令，工作目录不是沙箱。
- **独立部署**分别从各自卡片复制命令。即使环境编号相同，不同部署 UUID 也会得到独立的目录与服务。
- **复制数据库**会保留部署 UUID。若完整选择器相同，在同一系统账号下再次安装会操作原卡片，不会创建第二套服务。需要隔离文件访问权限时，使用不同系统账号或容器。

## 安装、绑定与安装器契约

### Web 一键安装步骤

1. 在 Studio「设置 → 环境」点「新建环境」创建卡片，按需设置 Bash、代理、MCP 和 Local Agent。语言服务器在目标机的 [Daemon 本地目录](#可选-lsp)管理。
2. 打开卡片安装弹窗，选择目标 OS 并点击「复制安装命令」。命令中的复合选择器用于本地安装；绑定码只能使用一次、30 分钟内有效，重签立即作废旧码。
3. 在目标机 Bash（Linux/macOS）或 PowerShell（Windows）粘贴执行。同机试用时在宿主机运行，不进 `app` 容器。等安装弹窗显示「已连接」，再确认环境就绪（`READY`）。

### 安装器安全契约

- 通过 HTTPS 或回环 HTTP 访问 Studio 时，命令使用页面 origin；通过非回环 HTTP 访问时弹窗仅生成本机 `http://localhost:<port>` 命令，直接以非回环 HTTP 请求安装脚本会返回拒装提示。
- **复制的命令含有绑定码**，不要转发、录屏或写入共享终端历史。命令通过环境变量 `KK_STUDIO_BIND_CODE` 传给安装器，再经 stdin 交给 `kk-cli daemon bind`，不进入下载 URL、`kk-cli` 参数或下载的脚本正文。网关须放行 `GET /api/platform/environments/{environmentId}/install-script`、同目录的 `uninstall-script` 和 `POST /api/daemon/bind`。路径和绑定请求使用数字环境 ID，宿主 CLI 还会核对返回的部署 UUID 与选择器一致。

**异机安装时，`localhost` 指执行命令的机器，不是管理终端。** 若目标机不能通过回环地址访问 Studio，请先用目标机可达的 HTTPS 地址打开页面，重新复制命令。

下表中 `<selector>` 均指 `<deploymentId>.<environmentId>`；版本须显式指定，不查找 `latest`。官方安装脚本入口（[`scripts/daemon/install.sh`](../../scripts/daemon/install.sh) / [`scripts/daemon/install.ps1`](../../scripts/daemon/install.ps1)）提供以下常用子命令（Unix 安装与更新展示 7 阶段进度：检查输入 → 解析版本 → 下载归档 → 校验解包 → 取外层锁 → 停启服务 → 稳定性验证）：

| 子命令 | Unix / Windows 关键参数（Windows 用 `-Env`、`-Version`、`-Studio`、`-DeleteCardData`） | 说明 |
| --- | --- | --- |
| `install` | `--env <selector> --version <ver> --studio <origin>`（另传 `KK_STUDIO_BIND_CODE`） | 绑定卡片、安装或重装发行版并启动常驻服务 |
| `update` | `--env <selector> --version <ver>` | 保留现有绑定，校验并替换为目标版本，验证失败时尝试回滚；拒绝与当前版本相同的目标版本 |
| `status` | `--env <selector>` | 退出码：`0` 表示 systemd active、launchd 已加载或计划任务 Running，`1` 未安装或非受管，`3` 已安装但未运行或未加载。`0` 不保证进程持续运行或已连接 Studio，另查卡片是否 `READY` |
| `recover` | 仅 Windows：`.\install.ps1 recover -Env <selector>` | 恢复中断的更新事务 |
| `uninstall` | `--env <selector> [--delete-card-data]`（Windows `-DeleteCardData`） | 停止并移除受管服务、程序和本卡片的 `skills/`；默认保留该卡片的配置、凭据与用户数据，附加清目录选项时在外层锁下**彻底删除整个 `<selector>/` 目录** |
| `help` | 无 | 打印精确用法 |

普通安装的验证时限环境变量：`DAEMON_VERIFY_TIMEOUT_SECONDS`（默认 `30`）、`DAEMON_VERIFY_STABLE_SECONDS`（默认 `3`），取值范围均为 0 到 3600 的整数。

## 固定布局与文件

默认根目录为 `~/.kk-studio/environments/`（Windows 为 `%USERPROFILE%\.kk-studio\environments\`），POSIX 目录权限 `0700`、私有文件 `0600`（Windows 为当前用户专用 ACL）：

```text
~/.kk-studio/environments/
├── install.lock                   # 本机单一外层操作锁（install / update / bind / uninstall 共用）
└── <deploymentId>.<environmentId>/
    ├── daemon.json                # studioOrigin、deploymentId、environmentId、environmentName、studioPublicKey
    ├── daemon.token               # 注册凭据（仅本地私有，不回显）
    ├── daemon.lock                # 本卡常驻进程独占运行锁
    ├── skills/                    # 卡片独立的平台技能目录
    ├── last-operation.json        # 官方安装流程发布的最近一次操作结果/诊断（≤ 4 KiB）
    ├── .update-job-<operationId>.json  # 外层在线更新任务自身失败的诊断（≤ 4 KiB）
    ├── managed-launcher.sh        # Unix 受管启动包装器（恢复未完成更新事务）
    ├── lib/kk-cli(.exe)           # 受管发行目录（含 runtime/code-server、ide-extension、localagent）
    ├── ide/                       # code-server 运行态、documents/ 共享草稿与 recovery/ 视图备份
    ├── lsp/                       # 本卡片受管语言服务器（按服务器 ID 与包摘要存放）
    ├── temp-manifest/             # 受管临时文件清单（每卡 2 GiB 配额、72h 保留、30min 清理）
    └── .work/                     # 暂存、更新验证与回滚工作区
```

当前程序固定在 `lib/`，不按 Daemon 版本建目录；`.work/` 是更新事务的暂存和恢复位置，不是历史版本库。更新中断时不要手动删除 `.work/` 或移动 `lib/`。

## 卡片设置与维护

### 在线配置同步

保存环境卡片配置后，运行中的 Daemon 无需重装即可在线接收：

- **基础配置（`ENVIRONMENT_CONFIG`）**：下发并在本地缓存 `proxy_url` 和共享 `bash_executable`。代理不会写入宿主工具链环境。
- **能力配置（`CAPABILITY_CONFIG`）**：进程变量、MCP 和 Local Agent 各自应用并回报结果；单项校验失败时保留该能力旧配置，在卡片与编辑弹窗检查报错字段。语言服务器的安装不由 Studio 配置下发。

### 技能与原生 Agent

环境所有者按顺序勾选技能包。一仓一包，Server 从 Git 获取并固定提交，更新须手动发起。筛选按技能名称精确匹配或用 `*`、`?` 通配，多条取并集，默认 `*`。Studio 将包同步到 `<卡片目录>/skills/<包 ID>/`。在有权限的执行中用 `kk-cli skill list` 核对包名，再用 `kk-cli skill list builtin` 检查内置技能路径。

Shell 和 Local 会话启动时取普通变量，再按包顺序覆盖同名值。stdio MCP 只叠加本服务的私有变量，不继承包变量。遇到 `variables` 校验错误，核对[保留名、大小写与合并限额](../environment/spec.md#受控进程变量)，不要在工单打印变量值。修复后检查能力回执，并在新进程验证。

**同步替换或删除技能时会处理整个技能目录，包括脚本生成的文件，即使任务仍在运行。** 要保留的数据请写到技能目录外。原生 CLI 由宿主机账号维护，探测不会代为安装：Pi 使用本机 `pi`，Bottega 使用随包提供的 `bottega.cjs` 命令行程序。

### 网络代理

卡片中的 `daemonConfig.proxyUrl` 仅用于 Daemon 连接 Studio、下载官方更新包、受管语言服务器及必要外联，**不覆盖** Bash 命令、LSP、code-server 或 IDE 终端的环境变量；且独立于 Studio 服务端自身的系统网络代理设置。

### 重装与更换 Studio 地址

**相同版本号需要替换程序时，请重装。** 在线更新按版本号判断，版本相同返回 `CURRENT`，不校验本机程序是否来自同一构建；手动 `update` 也会拒绝相同版本。重新创建 Studio 容器不会替换宿主机上的 Daemon。

重装、更换 Studio 访问域名或重新绑定凭证时，先确保本机任务已经结束，再从目标 Studio 打开对应卡片的安装弹窗，复制最新安装命令在原主机运行。安装器取得外层锁后停止受管服务，在运行锁保护下替换 `daemon.json` 与 `daemon.token`，再发布程序并启动服务，同时保留本机用户文件与工作区数据。重新绑定成功即轮换注册凭据；若后续步骤失败，旧凭据不会恢复。先核对本机服务、版本和 `READY`，失效的绑定码须重新签发。

### 手动更新

Daemon 无法连接或需要跨协议升级时，先确认主机能访问发行归档，再下载与 Studio 版本一致的官方安装脚本。用卡片的完整选择器与目标版本替换占位符后执行（不要使用环境名称或单独的数字）：

```bash
bash install.sh update --env '<selector>' --version '<version>'
```

```powershell
.\install.ps1 update -Env '<selector>' -Version '<version>'
```

### 受管在线更新

环境所有者可在 Studio 卡片或能力升级提示处触发一键在线更新（`POST /api/platform/environments/{id}/update-daemon`，其中 `{id}` 为数字环境 ID）。`CURRENT` 表示版本相同，`IN_PROGRESS` 表示已有更新在处理，`SENT_UNCONFIRMED` 只表示命令进入发送队列，不保证 Daemon 已接收。继续在卡片观察运行状态：

- Daemon 从 `control` 流收到目标版本后，拉起 OS 独立瞬时任务（`systemd-run` / `launchctl submit` / 一次性计划任务），用本机复合选择器执行备份、校验与替换，不重新绑定。在途工具调用或活跃 IDE 视图会阻止更新；先结束任务、保存并关闭视图，再查看卡片提示。
- 命令送达后，按下方的更新事务判断结果；仅看到服务启动不能认定更新完成。
- **外层任务失败独立记录**：外层瞬时任务自身失败（等待更新许可超时、安装器非零退出或 Windows 终止性错误）不改写官方发布的 `last-operation.json`，而是原子写入 `<卡片目录>/.update-job-<operationId>.json`（≤ 4 KiB）供本机排查。外层任务结束时只删除系统临时目录中的任务工作目录。
- **监视优先级**：原 Daemon 每秒检查一次同一 `operationId`，同 ID 的官方终态（`last-operation.json`）优先于外层失败文件。没有官方终态且读到合法外层失败文件时报告外层失败提示并停止监视；两者都只输出固定提示文本，不转发文件正文。因此迟到的外层失败不会覆盖较新安装结果或官方失败诊断。JSON 字段、跳过写入条件、清理保留与固定提示全文见[在线更新规格](../environment/spec.md#在线更新)。

### 更新中断与回滚

手动 `update` 和在线更新都保留绑定。普通安装的 30 秒启动窗口不适用于更新。判断是否需要恢复时，先看新程序是否已通过验证：

```mermaid
---
title: 更新事务
---
flowchart TD
  A["校验归档、暂存程序和快照"] --> B["停服、替换、启动候选版本"]
  B --> C{"目标版本连接稳定？"}
  C -->|是| D["提交更新"]
  C -->|否或替换中断| E["尝试恢复旧程序与快照"]
  E --> F["核对旧版本是否重新在线"]
```

安装器要求 **120 秒内以目标版本进入 `READY`**，随后同一版本、进程 ID 和连接代次持续有效 **60 秒**。回滚后即使卡片重新在线，也要核对版本，不能把旧程序恢复当成更新成功。

1. **保留事务现场。** 不要删除 `.work/`、移动 `lib/` 或并行重装。Unix 受管服务启动时由 `managed-launcher.sh` 处理未完成事务；Windows 由登录恢复任务处理，也可用原账号执行 `.\install.ps1 recover -Env '<selector>'`。遇到锁忙先等现有操作结束。
2. **核对结果。** 在卡片目录查看 `last-operation.json` 的操作 ID、阶段与结果，结合 `lib/kk-cli --version`（Windows 为 `.\lib\kk-cli.exe --version`）和卡片 `READY` 判断。回滚未证实在线时按[前台诊断](#前台诊断与常见错误)排查；重启后可重放上报回滚失败。
3. **分清快照范围。** Unix 保存匹配的 `configuration-<64 位小写十六进制摘要>.json` 和 `runtime-invocations.json`，合计最多 17 个文件、64 MiB；Windows 保存 `daemon.json`、当前签发方对应的配置缓存和调用记录。都不回退 `daemon.token`、项目文件或 IDE 草稿。

### 主机备份与 Git 快照故障

重装或删除数据前，先结束任务、保存草稿，确认没有安装或更新在进行，再停服备份卡片目录和实际工作目录。备份含注册凭据，限制为服务账号可读，不要上传到工单。卡片备份不能代替项目备份，恢复旧文件也不能撤销服务端凭据轮换。

受管 Git 工作区检查返回 `REPOSITORY_UNAVAILABLE` 时，若存在 `refs/kk-studio/index-pending/<threadId>`，表示快照引用已发布但索引同步尚未确认。**先停写，保留并备份仓库、索引和工作目录。** 不要重置索引、强删标记、强制清理或重建；操作映射存在也不代表成功。核实原有暂存和后续编辑，不能确认归属时保留现场交给仓库维护者。

## 可选 LSP

语言服务器由当前 Daemon 按卡片管理，不从 Studio 接收命令或 LSP 配置，不把工作区 `PATH` 中的同名程序当作受管服务器。查看、安装、卸载和查询均通过当前环境的活跃 Builtin 或 Local 执行调用 `kk-cli lsp`；宿主终端直接运行不能取代执行句柄，句柄不得跨回合转交。

1. 在目标环境的执行中运行 `kk-cli lsp list`，确认服务器 ID、状态和原因。列表不会下载或启动服务器。
2. 对 `NOT_INSTALLED` 的服务器运行 `kk-cli lsp install <SERVER>`。Daemon 从内置清单所列的固定发布地址下载，验证 SHA-256 后存入 `<卡片目录>/lsp/<SERVER>/<包摘要>/`。安装不需在 Studio 填写 JSON。成功后再运行 `kk-cli lsp list`，并用 `kk-cli lsp goto-definition <PATH> --line <LINE> --character <COLUMN>` 验证目标项目。行列从 1 开始，省略列时取第 1 列；查询读取磁盘文件，先保存编辑器草稿。
3. 需要移除时由环境所有者在该环境的活跃执行内运行 `kk-cli lsp uninstall <SERVER>`，只移除受管包。若返回 `LSP_IN_USE`，等查询或启动结束后再试，不要直接删目录。

| 状态或原因 | 处理 |
| --- | --- |
| `AVAILABLE` | 可按需启动。查询失败时检查文件类型、项目根、工作目录及 Daemon 的 Bash 登录环境 |
| `NO_INSTALL_PLAN` | 当前无受管安装方案。`jdtls`、`rust-analyzer` 没有受管发布包，`clangd` 没有 Linux/arm64 包；目录出现某个 ID 不等于该平台可安装 |
| `RUNTIME_MISSING` | `pyright` 与 `typescript-language-server` 使用随发行包提供的 Node 24（或更高版本）；`gopls` 需要 Daemon 认可的标准安装路径中的 Go 1.26 或更高版本。修复依赖后重启 Daemon 并复查状态 |
| 下载失败或 `INTEGRITY_FAILED` | 核对 Daemon 到官方发布站点的网络、卡片代理与本地存储权限。不要跳过摘要校验或替换可执行入口；发现已安装包损坏时，由环境所有者卸载后按清单重装 |

## 本地 IDE 草稿恢复

受管 IDE 依赖[独立 IDE Origin](deployment.md#studio-与-ide-origin)、就绪的 Daemon 及随包 code-server，不能用外部 code-server 替代。主站可用但 IDE 打不开时，先查 Origin 与 `ide` 能力；页面打开但编辑连接失败时，再查浏览器到 Daemon 的中继或 P2P 通道。HTTP 环境的 Webview 等功能仍受浏览器安全上下文限制。

**先区分共享草稿和视图备份。** 同一环境内已同步的普通文本草稿由 Daemon 保存在 `<卡片数据目录>/ide/documents/`，不随关闭视图而删除。可以在该环境的新工作台用 `Open Unsaved Shared Document` 打开并检查，不要用视图备份直接覆盖共享草稿。卸载时删除整个卡片数据目录会同时删除两类数据。

视图租约到期或环境使用权被撤销时，Daemon 会先检查未保存的内容。无法确认已保存或已完整备份时，视图可能仍占用容量，具体条件见[回收与撤权](../server/ide/spec.md#回收与撤权)。

异常视图已持久化的备份位于 `<卡片数据目录>/ide/recovery/<viewId>.json`，上一份为 `.<viewId>.prior`。由原用户在浏览器恢复，**保持 Daemon 在线**，不需要重开原视图。

1. 登录原账号，在 IDE 环境列表找到状态为 `READY` 的原环境，选 **恢复备份**。按时间和完整性标记查找，必要时加载更多。列表仅显示该用户在当前环境可读取的记录，不完整的备份可能缺少文档。
2. 逐个打开文档，核对路径，可编辑显示的文本，再选 **导出副本**。在浏览器下载目录检查 `recovered.txt`，按原路径分别命名保存。此操作不写回宿主文件。切换文档或关闭前先导出修改。
3. 确认所有需要的文档都已另存，才删除并再次确认。删除针对整份备份，不只当前文档。操作失败先检查环境使用权和连接，重新打开列表核对版本；不要删除卡片目录或借用他人账号。

## 卸载、删除与排错

### 卸载服务与删除环境卡片

- **卸载**：在删除 Studio 卡片之前打开「卸载环境」，核对复合选择器，再到原服务账号的终端运行卸载命令。命令不含绑定码，默认移除 OS 服务、程序和本卡片的 `skills/`，保留配置、凭据与用户数据。
- **彻底卸载**：要删除整个 `<selector>/` 目录，须在受管程序仍在时勾选**「同时删除本机卡片目录」**，再复制并运行带 `--delete-card-data` 或 `-DeleteCardData` 的命令。默认卸载后，脚本无法再用已移除的程序获取操作锁，此时加上删除选项也不会删除剩余数据。
- **删除卡片**：在 Studio 中直接点击「删除环境」。若 Daemon 仍在线，服务端返回 `409 ENVIRONMENT_ONLINE` 并引导先卸载；离线后可删除；有活动 Work 或因历史引用无法物理删除时，改为软删并清除服务端绑定码和注册凭据，释放同名名额。删除卡片不会自动清理宿主机目录。

### 前台诊断与常见错误

在原服务账号下运行以下命令，先把 `SELECTOR` 设为完整选择器。先用 `bash install.sh status --env "$SELECTOR"`（Windows：`.\install.ps1 status -Env $SELECTOR`）检查服务，再用 `daemon check` 检查本机配置。两者都不能证明已连接 Studio。仅在需要前台连接时才运行 `daemon start`，先停止该卡片的受管服务，避免争用运行锁；排查结束后退出前台进程，再恢复受管服务。`check` / `start` 也接受唯一匹配的卡片名或环境数字 ID；遇到同名或同号卡片时用完整选择器。Windows 使用 `%USERPROFILE%` 下对应目录中的 `lib\kk-cli.exe`。

```bash
DATA="$HOME/.kk-studio/environments/${SELECTOR:?}"
CLI="$DATA/lib/kk-cli"
"$CLI" daemon check "$SELECTOR"
# 仅在受管服务已停止后执行
"$CLI" daemon start "$SELECTOR" --runtime-dir "$DATA/lib"
```

| 现象 / 报错 | 根因与处理 |
| --- | --- |
| `本机另一个安装操作正在执行` | 本机已有任意卡片的 `install` / `update` / `uninstall` 持有外层 `~/.kk-studio/environments/install.lock`；等待其结束即可，勿手动删锁 |
| `kk-cli: daemon stopped: Studio rejected registration` / Daemon 退出码 `0` 停止 | 协议版本不匹配或卡片凭据已失效；按[跨协议版本升级](#跨协议版本升级)或[重装与更换 Studio 地址](#重装与更换-studio-地址)处理 |
| 服务已加载但卡片不 `READY` | 先核对完整选择器、版本、主站 Origin、代理与 `/ws/daemon` 升级。Linux 可用 `journalctl --user -u "kk-cli-${SELECTOR}.service"`；macOS 在卡片目录检查标准输出和错误日志；Windows 查计划任务状态、最近结果与卡片的操作诊断。不要读取或回显 `daemon.token` |
| `BIND_CODE_INVALID` 或绑定返回部署不匹配 | 检查脚本 URL 与参数是否来自目标 Studio、选择器是否完整；过期、已兑换或重新签发过的码不可重用 |
| 卡片在线但某项能力不可用 | 检查能力协商和本机运行依赖。契约过旧时由环境所有者更新；仅缺某个语言服务器时按[可选 LSP](#可选-lsp)处理 |
| 卡片在线但配置报字段错误 | 对应能力的 `CAPABILITY_CONFIG` 校验失败，当前仍运行旧配置；在卡片编辑弹窗按报错修正后重新保存 |
| 在线更新报 `update job failed; check local .update-job-<operationId>.json` | 外层任务失败且无同 ID 官方终态覆盖；在卡片目录查看该 JSON 与 `last-operation.json`，核对程序版本与 `READY` 状态后决定重试在线更新或[手动更新](#手动更新) |
| `daemon check` 报权限错误 | 卡片目录或 `daemon.json`/`daemon.token` 权限过宽；恢复 POSIX `0700`/`0600` 或 Windows 仅当前用户 ACL |

## 参考文档

- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考
- [Daemon 规格契约](../environment/spec.md)：Daemon 卡片目录权限、双重锁、运行时限额及验收入口
- [连接与能力架构](../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [IDE 规格契约](../server/ide/spec.md)：IDE 控制协议命令、视图管理接口、错误码、Cookie 续期与回收撤权

---

上级：[部署与维护](README.md) · [文档入口](../README.md)
