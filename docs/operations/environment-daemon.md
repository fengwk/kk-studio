# Environment Daemon 安装与运行

首次接入主机，先核对[前置条件与平台](#前置条件与平台)，再按 [Web 一键安装步骤](#web-一键安装步骤)绑定卡片。请用准备运行服务的账号安装：文件操作、命令、检索、LSP、Local Agent 与受管 IDE 都使用该账号的系统权限，Daemon 不提供文件系统沙箱。

**一张 Environment 卡片对应一套独立安装**：卡片目录、运行锁与 OS 常驻服务均以规范 UUID 隔离，互不共享；同一账号下各卡片的安装、更新、绑定与卸载由外层文件锁 `~/.kk-studio/environments/install.lock` 串行保护。

目标主机无需 Go、Node、JDK 或 Git，归档自带 `kk-cli`、受管 code-server（含 Node 24）、LocalAgent bridge 与 IDE 扩展。详细参考分别见 [kk-cli 命令参考](../environment/kk-cli.md)、[连接与能力架构](../connection-and-capabilities.md) 与 [Daemon 规格契约](../environment/spec.md)。

```mermaid
---
title: Daemon 安装流程
---
flowchart TD
  Card["Studio 签发 30m 绑定码"] --> Cmd["目标机运行安装命令"]
  Cmd --> DL["下载归档并校验 SHA256"]
  DL --> Kind{"已有卡片目录？"}
  Kind -->|否| New["绑定建目录后<br>安装器取锁"]
  Kind -->|是| Bind["安装器取锁后<br>停服并重新绑定"]
  New --> Start["发布程序 · 启动 OS 服务"]
  Bind --> Start
  Start --> Verify["健康验证 · READY · 释放锁"]
```

## 跨协议版本升级

Studio 与 Daemon 使用同一发行版本，控制协议版本为 `1`。

Studio 按需将技能同步到 `<卡片根>/skills/<技能 ID>/`，不读取 `~/.agents/skills/`。更新和清理会替换或删除整个技能目录，包括脚本生成的文件，即使任务仍在运行。请将要保留的数据写到其他位置。原生 CLI 由宿主机账号维护，探测不会代为安装。Pi 使用本机 `pi`；Bottega 使用随包 SDK。

- 控制协议不匹配时，Studio 在注册阶段返回 `UNAUTHORIZED`，Daemon 向 stderr 打印停止说明后以退出码 `0` 主动退出（不自动重连，也无法走在线更新），防止 systemd / launchd 无限重启。
- 处理方式：在目标主机执行[手动更新](#手动更新)到匹配版本的 `kk-cli`；若需换绑或重装，直接从环境卡片复制安装命令按[重装与更换 Studio 地址](#重装与更换-studio-地址)执行，随后用 `--version` 与卡片 `READY` 状态确认恢复。

### 运维侧连接与版本要点

- **P2P 与仅中继**：跨主机直连需目标机允许入站 UDP 并在系统网络设置配置 STUN（可选固定 UDP 端口便于防火墙放行）；共享环境所有者可在卡片开启 `relayOnly` 禁止非 owner 建立 P2P。
- **前端版本刷新**：浏览器连 `/ws/client?build=<version>` 发现版本落后时，Studio 以 `4000 STUDIO_VERSION_CHANGED` 关闭并提示刷新页面，**只需刷新浏览器，无需重装 Daemon**。
- **`TARGET_CHANGED`**：目标实例已变化，本次开流被拒。若此前已发起操作，须向原实例核对回执，不能据此认定操作未执行。确认未启动后再等新实例 `READY` 并重新发起。

## 前置条件与平台

主机须提供 **Bash** 与平台服务管理器，并能直接或经代理访问 Studio 与 GitHub（下载官方安装器与 Release 归档）。

| 平台 | 额外要求 | 每张卡片的常驻服务与管理标记 |
| --- | --- | --- |
| **Linux** | `systemctl --user`、`curl`、`sha256sum` 或 `shasum` | `kk-cli-<UUID>.service`（经 `managed-launcher.sh`，systemd 在 300 秒窗口内最多允许 5 次启动尝试；首行 `# Managed by scripts/daemon/install.sh`）；注销后保持运行需管理员执行 `loginctl enable-linger <用户>` |
| **macOS** | 图形登录会话域 `gui/$(id -u)`、`curl`、`sha256sum` 或 `shasum` | `fun.fengwk.kkstudio.kk-cli.<UUID>` LaunchAgent（经 `managed-launcher.sh`；第二行 `<!-- Managed by scripts/daemon/install.sh -->`；日志写入 `daemon.stdout.log` / `daemon.stderr.log`） |
| **Windows 10/11** | PowerShell 5.1/7、ScheduledTasks、可用 Bash（如 Git Bash） | 当前用户 AtLogOn 计划任务（非 Windows Service，不捕获 stdout/stderr）+ 独立更新恢复任务；Description 为 `Managed by scripts/daemon/install.ps1; ownerSid=<SID>; environmentId=<UUID>` |

### 同一台机器接入多套 Studio

同一环境供多个 ChatSpace 使用无需重复安装。若需接入两套**独立部署**的 Studio，须在两边各自新建不同 UUID 的卡片并分别安装；克隆数据库产生的同 UUID 卡片禁止在同一 OS 账号下混装。需要隔离不同 Studio 权限时，使用不同 OS 账号或容器。

## 安装、绑定与安装器契约

### Web 一键安装步骤

1. 在 Studio「设置 → Environment」创建卡片并保存所需配置（Bash、代理、MCP、LSP、Local Agent）。
2. 打开卡片安装弹窗，选择目标 OS 并点击「复制安装命令」（30 分钟内有效，重签立即作废旧码）。
3. 在目标机 Bash（Linux/macOS）或 PowerShell（Windows）粘贴执行，等待 Studio 卡片显示「已连接（READY）」。

### 安装器安全契约

- 通过 HTTPS 或回环 HTTP 访问 Studio 时，命令使用页面 origin；通过非回环 HTTP 访问时弹窗仅生成本机 `http://localhost:<port>` 命令，直接以非回环 HTTP 请求安装脚本会返回拒装提示。
- **复制的命令含有绑定码**，不要转发、录屏或写入共享终端历史。命令通过环境变量 `KK_STUDIO_BIND_CODE` 传给安装器，再经 stdin 交给 `kk-cli daemon bind`，不进入下载 URL、`kk-cli` 参数或下载的脚本正文。网关须放行 `GET /api/platform/environments/{environmentId}/install-script`、同目录的 `uninstall-script` 和 `POST /api/daemon/bind`。
- 新卡目录不存在时，`daemon bind` 自行取得外层锁并创建卡片目录。已有卡片由安装器先取得外层锁、停服，再传 `--install-lock-held` 给绑定命令复用锁。
- 官方安装脚本入口（[`scripts/daemon/install.sh`](../../scripts/daemon/install.sh) / [`scripts/daemon/install.ps1`](../../scripts/daemon/install.ps1)）提供以下常用子命令（Unix 安装与更新展示 7 阶段进度：检查输入 → 解析版本 → 下载归档 → 校验解包 → 取外层锁 → 停启服务 → 稳定性验证）：

| 子命令 | Unix / Windows 关键参数（Windows 用 `-Env`、`-Version`、`-Studio`、`-DeleteCardData`） | 说明 |
| --- | --- | --- |
| `install` | `--env <UUID> --version <ver> --studio <origin>`（另传 `KK_STUDIO_BIND_CODE`） | 绑定卡片、安装或重装发行版并启动常驻服务 |
| `update` | `--env <UUID> --version <ver>` | 保留现有绑定，校验并替换为目标版本，验证失败时尝试回滚；拒绝与当前版本相同的目标版本 |
| `status` | `--env <UUID>` | 退出码：`0` 表示服务管理器报告运行（Linux systemd active、macOS launchd 已加载、Windows 计划任务 Running），`1` 未安装或非受管，`3` 已安装但未运行或未加载。`0` 不表示已连接 Studio，另查卡片是否 `READY` |
| `recover` | 仅 Windows：`.\install.ps1 recover -Env <UUID>` | 恢复中断的更新事务 |
| `uninstall` | `--env <UUID> [--delete-card-data]`（Windows `-DeleteCardData`） | 停止并移除受管服务、程序和本卡片的 `skills/`；默认保留该卡片的配置、凭据与用户数据，附加清目录选项时在外层锁下**彻底删除整个 `<UUID>/` 目录** |
| `help` | 无 | 打印精确用法 |

常用验证时限环境变量：`DAEMON_VERIFY_TIMEOUT_SECONDS`（默认 `30`）、`DAEMON_VERIFY_STABLE_SECONDS`（默认 `3`），取值范围均为 0 到 3600 的整数。

## 固定布局与文件

默认根目录为 `~/.kk-studio/environments/`（Windows 为 `%USERPROFILE%\.kk-studio\environments\`），POSIX 目录权限 `0700`、私有文件 `0600`（Windows 为当前用户专用 ACL）：

```text
~/.kk-studio/environments/
├── install.lock                   # 本机单一外层操作锁（install / update / bind / uninstall 共用）
└── <environment-uuid>/
    ├── daemon.json                # 卡片元数据：studioOrigin、environmentId、environmentName、studioPublicKey
    ├── daemon.token               # 注册凭据（仅本地私有，不回显）
    ├── daemon.lock                # 本卡常驻进程独占运行锁
    ├── skills/                    # 卡片独立的平台技能目录
    ├── last-operation.json        # 官方安装流程发布的最近一次操作结果/诊断（≤ 4 KiB）
    ├── .update-job-<operationId>.json  # 外层在线更新任务自身失败的诊断（≤ 4 KiB）
    ├── managed-launcher.sh        # Unix 受管启动包装器（恢复未完成更新事务）
    ├── lib/kk-cli(.exe)           # 受管发行目录（含 runtime/code-server、ide-extension、localagent）
    ├── ide/                       # code-server 运行态与 recovery/ 草稿恢复目录
    ├── temp-manifest/             # 受管临时文件清单（每卡 2 GiB 配额、72h 保留、30min 清理）
    └── .work/                     # 暂存与更新回滚工作区
```

## 卡片设置与维护

### 在线配置同步与网络代理

保存环境卡片配置后，运行中的 Daemon 无需重装即可在线接收：

- **基础配置（`ENVIRONMENT_CONFIG`）**：下发 `proxy_url` 与共享 `bash_executable`（仅此两项缓存于本地）；配置变更后 Bash/LSP/code-server/IDE 终端仍沿用宿主机进程环境。
- **能力配置（`CAPABILITY_CONFIG`）**：MCP、LSP 与 Local Agent 经 `capabilities` 流独立应用并回报结果；单项校验失败时保留该能力旧配置并在卡片与编辑弹窗展示具体错误字段，不影响其余能力。

### 网络代理

卡片中的 `daemonConfig.proxyUrl` 仅用于 Daemon 连接 Studio、下载官方更新包与必要外联，**不覆盖** Bash 命令、LSP、code-server 或 IDE 终端的环境变量；且独立于 Studio 服务端自身的系统网络代理设置。

### 重装与更换 Studio 地址

**相同版本号需要替换程序时，请重装。** 在线更新按版本号判断，版本相同返回 `CURRENT`，不校验本机程序是否来自同一构建；手动 `update` 也会拒绝相同版本。重新创建 Studio 容器不会替换宿主机上的 Daemon。

重装、更换 Studio 访问域名或重新绑定凭证时，先确保本机任务已经结束，再从目标 Studio 打开对应卡片的安装弹窗，复制最新安装命令在原主机运行。安装器自动抢占外层锁、停止受管服务、等待 `daemon.lock` 释放、原子替换 `daemon.json` 与 `daemon.token` 并重启服务，同时保留本机用户文件与工作区数据。

### 手动更新

Daemon 无法连接或需要跨协议升级时，先确认主机能访问发行归档，再下载与 Studio 版本一致的官方安装脚本。将下列占位符替换为卡片 UUID 和目标版本后执行：

```bash
# Unix
bash install.sh update --env <UUID> --version <version>
# Windows PowerShell
.\install.ps1 update -Env <UUID> -Version <version>
```

### 受管在线更新

环境所有者可在 Studio 卡片或能力升级提示处触发一键在线更新（`POST /api/platform/environments/{id}/update-daemon`，状态为 `CURRENT` / `IN_PROGRESS` / `SENT_UNCONFIRMED`）：

- Daemon 从 `control` 流收到目标版本后拉起 OS 独立瞬时任务（`systemd-run` / `launchctl submit` / 一次性计划任务）执行备份、校验与替换；在途工具调用或活跃 IDE 视图会阻止更新并显示原因。
- 成功标准为 **120 秒内以目标版本 `READY` 且之后 60 秒持续同进程在线**；验证失败时安装器尝试恢复原程序及备份范围内的配置缓存和调用记录，不回退绑定凭据或工作区文件。官方安装器与回滚结果写入 `last-operation.json`（其中回滚失败可在重启后重放上报）。
- **外层任务失败独立记录**：外层瞬时任务自身失败（等待更新许可超时、安装器非零退出或 Windows 脚本捕获的终止性错误）不改写 `last-operation.json`，而是原子写入 `<卡片目录>/.update-job-<operationId>.json`。文件不超过 4 KiB，记录 `operationId`、`type:"update"`、`targetVersion`、`phase:"job"`、`result:"failed"`、`time` 和 `errorCode:"installer"`；若 `last-operation.json` 已有相同 `operationId` 记录，或存在受管更新标记（Unix `.work/managed-transaction`、Windows `.work/managed-upgrade`），则跳过写入。文件保留在卡片目录供本机排查（准备下一次更新作业前按修改时间保留最近 8 份并清理超过 24 小时的遗留临时文件），外层任务结束时只删除系统临时目录中的任务工作目录。
- **监视优先级**：原 Daemon 每秒检查一次同一 `operationId`：优先看 `last-operation.json` 中该 ID 的终态记录（`failed` 报 `official installer failed; check local last-operation.json`，`succeeded` 不报失败并忽略外层文件）；只有没有对应官方终态时，才在读取到合法的外层失败文件后报 `update job failed; check local .update-job-<operationId>.json` 并停止监视。两种提示都是固定文本，不转发文件内任意内容。因此迟到的外层失败（例如许可超时晚于一次新安装完成）不会覆盖较新安装结果或官方失败诊断。

## 可选 LSP

LSP 客户端已内嵌在 `kk-cli` 中，启动时采样非交互登录 Bash 环境以发现语言服务器。除使用主机已安装的语言服务器外，可用受管 CLI 安装内置 TypeScript Profile（Linux/amd64，需 `npm` 与 Node.js 18+）：

```bash
# 先设置 ENV_ID 为卡片 UUID，并将 /abs/path/to/lsp-lib 替换为实际绝对路径
CLI="$HOME/.kk-studio/environments/${ENV_ID:?}/lib/kk-cli"
"$CLI" --lsp-profiles
"$CLI" --install-lsp typescript-language-server-4.3.4_typescript-5.8.3 /abs/path/to/lsp-lib
"$CLI" --lsp-config typescript-language-server-4.3.4_typescript-5.8.3 /abs/path/to/lsp-lib
```

把 `--lsp-config` 输出的 JSON 填入环境卡片的 LSP 设置并保存，检查 `lsp` 能力是否已启用及配置是否成功应用。安装只准备语言服务器文件，不会自动更新卡片。管理命令从主机终端直接运行，不需要 Agent 执行句柄；查询用的 [`kk-cli lsp`](../environment/kk-cli.md#15-lsp--定义工作区符号与-java-类) 只在该 Daemon 的活跃 Builtin 或 Local 执行内可用。

## 本地 IDE 草稿恢复

托管 IDE 视图在到期回收或撤权时若已持久化未保存草稿（规则见 [IDE 回收与撤权](../server/ide/spec.md#回收与撤权)），备份保存在 `<卡片数据目录>/ide/recovery/<viewId>.json`（含上一代 `.<viewId>.prior`）。运维人员可在宿主机使用不读取配置与凭据的专用子命令取回：

```bash
# 先设置 ENV_ID 为卡片 UUID；从 list 结果选择 VIEW_ID，取上一代时追加 .prior
DATA="$HOME/.kk-studio/environments/${ENV_ID:?}"
CLI="$DATA/lib/kk-cli"
"$CLI" ide-recovery list --data-dir "$DATA"
# 以下二选一，仅 Linux/macOS
"$CLI" ide-recovery export "${VIEW_ID:?}" /abs/out/draft.json --data-dir "$DATA"
"$CLI" ide-recovery archive "${VIEW_ID:?}" /abs/out/archive.json --data-dir "$DATA"
```

输出必须是恢复目录外的新文件，使用绝对路径，独占创建为 `0600`。`export` 保留源记录；**`archive` 须先停 Daemon**，取得运行锁并持久化副本后会删除所选源记录。若删除失败，保留已写出的副本，先检查两处文件再处理。

Windows 因不提供同等级属主私有文件权限，仅支持 `list`，未保存草稿的视图会延后清理而非强制丢弃。

## 卸载、删除与排错

### 卸载服务与删除环境卡片

- **卸载**：从 Studio 环境卡片打开「卸载环境」弹窗复制对应命令运行；总是移除 OS 服务、程序和本卡片的 `skills/`，默认保留该卡片的配置、凭据与用户数据，勾选**「同时删除本机卡片目录」**（对应 `--delete-card-data` / `-DeleteCardData`）将在外层锁保护下彻底清空整个 `<UUID>/` 目录。
- **删除卡片**：在 Studio 中直接点击「删除环境」。若 Daemon 仍在线，服务端返回 `409 ENVIRONMENT_ONLINE` 并引导先卸载；离线后直接删除（无历史引用物理删，有历史会话或排期引用时软删清凭据并立即释放同名名额）。

### 前台诊断与常见错误

先设置 `ENV_ID` 为卡片 UUID 并校验卡片。需要前台启动时，先停止受管服务，避免争用运行锁：

```bash
CLI="$HOME/.kk-studio/environments/${ENV_ID:?}/lib/kk-cli"
"$CLI" daemon check "$ENV_ID"
"$CLI" daemon start "$ENV_ID"
```

| 现象 / 报错 | 根因与处理 |
| --- | --- |
| `本机另一个安装操作正在执行` | 本机已有任意卡片的 `install` / `update` / `uninstall` 持有外层 `~/.kk-studio/environments/install.lock`；等待其结束即可，勿手动删锁 |
| `kk-cli: daemon stopped: Studio rejected registration` / Daemon 退出码 `0` 停止 | 协议版本不匹配或卡片凭据已失效；按[跨协议版本升级](#跨协议版本升级)或[重装与更换 Studio 地址](#重装与更换-studio-地址)处理 |
| 卡片在线但某项能力不可用 | Daemon 未协商启用该能力（如缺少 code-server 或契约版本不匹配）；由环境所有者触发在线更新 |
| 卡片在线但配置报字段错误 | 对应能力的 `CAPABILITY_CONFIG` 校验失败，当前仍运行旧配置；在卡片编辑弹窗按报错修正后重新保存 |
| 在线更新报 `update job failed; check local .update-job-<operationId>.json` | 外层瞬时更新任务失败且没有同 `operationId` 的官方终态覆盖它；在卡片目录查看该 JSON 与 `last-operation.json`，核对当前程序版本和卡片是否 `READY`，再决定重试在线更新或执行[手动更新](#手动更新) |
| `daemon check` 报权限错误 | 卡片目录或 `daemon.json`/`daemon.token` 权限过宽；恢复 POSIX `0700`/`0600` 或 Windows 仅当前用户 ACL |

## 参考文档

- [kk-cli 命令参考](../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考
- [Daemon 规格契约](../environment/spec.md)：Daemon 卡片目录权限、双重锁、运行时限额及验收入口
- [连接与能力架构](../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [IDE 规格契约](../server/ide/spec.md)：IDE 控制协议命令、视图管理接口、错误码、Cookie 续期与回收撤权

---

上级：[系统设计](../system-design.md)
