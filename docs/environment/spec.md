# Daemon 规格契约

排查 `kk-cli daemon start CARD` 时，先确认卡片选择器、运行锁和发行目录。已连接但调用失败时，按请求类型核对限额和授权；断线后要区分原子调用、跨环境操作和本地 Agent 回合，它们各有自己的回执。

## 发行基线与卡片布局

- **工具链与运行时**：源码位于 [`environment/`](../../environment/)（Go `1.27.4`）；目标主机无需安装 Go、JDK 或 Node，发行包复用受管 code-server `4.151.0-kk.1` 内嵌的 Node `24.22.3`（详见 [`environment/runtime-manifest.json`](../../environment/runtime-manifest.json)）。
- **协议唯一源**：Protobuf 协议源位于 [`server/platform/daemon-server/src/main/protocol`](../../server/platform/daemon-server/src/main/protocol)，能力版本及对应协议、参数约束文件以[共享版本表](../../server/platform/daemon-server/src/main/protocol/capability-versions.json)为准。`environment/internal/protocol/` 中的 `.pb.go` 是生成物。

### 绑定、启动与卸载

- **选择器**：`<selector>` 为 `<deploymentId>.<environmentId>`。`deploymentId` 为 Studio 部署的规范小写 UUID，不是凭据；`environmentId` 为 `1..9223372036854775807` 的规范十进制，无符号、空白和前导零。官方安装脚本的 `--env` / `-Env` 及 `kk-cli daemon bind --env` 必须使用完整选择器。`daemon start` / `daemon check` 也接受唯一的数字编号或精确卡片名称：找不到时先绑定；多张卡片匹配时拒绝，改用完整选择器。
- **卡片目录与权限**：单卡目录为 `<card-root>/<selector>/`（下文简称 `<card>`），`--card-root` 默认 `~/.kk-studio/environments/`，POSIX 目录权限 `0700`、`daemon.json` 与 `daemon.token` 权限 `0600`（Windows 使用当前用户专用 ACL）。`daemon.json` 存储 `studioOrigin`、字符串 `environmentId`、`deploymentId`、`environmentName` 与 32 字节 X25519 `studioPublicKey`。注册确认的部署 UUID 必须与卡片一致。
- **双重锁与发行目录**：外层操作锁为 `<card-root>/install.lock`（官方安装器已持锁时传内部标志 `--install-lock-held` 复用），单卡运行锁为 `<card>/daemon.lock`。受管程序固定在 `<card>/lib/kk-cli(.exe)`，同级包含 `runtime/code-server/`、`ide-extension/` 与 `runtime/localagent/`，不按发行版本建目录。卡片数据不随 `lib/` 的更新替换。
- **中断清理**：Daemon 持有卡片运行锁后，先清理本卡片的进程状态，再处理 IDE 通信目录、扩展暂存、受管语言服务暂存和更新临时目录。语言服务只在启动服务前清理本卡片 `<card>/lsp/` 直属的 `.install-<数字>` 和 `.uninstall-<数字>` 暂存目录。系统临时目录区分卡片及其数据路径。清理不跟随目录链接，仍有活动进程或无法确认时保留目录，清理失败记录警告。
- **卸载与离线删除**：默认卸载移除服务、程序和本卡片的 `skills/`（不跟随符号链接），保留配置、凭据与用户数据。要在外层锁保护下删除整个 `<card>/`，须在受管程序仍在时传入 `--delete-card-data`（Windows `-DeleteCardData`）。缺少受管程序时，脚本无法获取操作锁，拒绝删除剩余数据。离线后可在 Studio 调用 `DELETE /api/platform/environments/{id}?expectedVersion=<n>`（在线返回 **409 `ENVIRONMENT_ONLINE`**）。

新卡片先在同一根目录的私有暂存目录写入元数据与凭据，再发布整个目录。重新绑定已有卡片时，Daemon 在运行锁内复核元数据和凭据未变化，以元数据重命名为提交点；中断后在下次持锁打开卡片时恢复。本地恢复不撤销 Server 已完成的凭据兑换。

## 在线更新

`UPDATE` 要求 `operationId` 为小写 UUID，`targetVersion` 匹配 `[0-9A-Za-z._+-]{1,64}`，拒绝未知字段。Daemon 一次只接受一个更新，按以下顺序处理：

1. 更新中，同 ID 不得改版本；同 ID 已准备好时重发 `UPDATE_PREPARED`，其余同目标请求只报告状态。不同目标返回 `UPDATE_FAILED`。
2. 没有活动更新时，按 ID 查进程内回执缓存（最多 8 项），同参数重发回执，改参数报错。未命中且目标就是当前版本时只报告状态。
3. 正在恢复或观察受管更新、有受保护的调用、IDE 命令、视图、清理或数据流占用，或未配置受管更新时返回 `UPDATE_FAILED`。接受后报告 `UPDATE_ACCEPTED`。`UPDATE_PREPARED` 仅表示已准备交接，在失败或进程退出前仍占用更新名额。

Linux 和 macOS 安装器在停服等待、归档暂存、发布和恢复等步骤复核安装锁助手。检查发现失锁就停止修改受管目录，保留可能属于继任者的事务，释放本次私有资源。检查点不能保证单个系统命令执行期间助手始终存活。

**外层更新任务与官方结果隔离**：`last-operation.json` 只由持外层安装锁的官方安装流程发布。外层瞬时任务（Unix `run.sh`、Windows 一次性计划任务脚本）自身失败（如等待更新许可超时或安装器非零退出）时不改写 `last-operation.json`，而是写入卡片目录下的 `.update-job-<operationId>.json`：

- 文件为不超过 **4096** 字节的 JSON，字段为 `operationId`、`type:"update"`、`targetVersion`、`phase:"job"`、`result:"failed"`、`time`（Unix 毫秒时间戳）和 `errorCode:"installer"`。通过私有临时文件原子重命名发布（Unix 权限 `0600`，Windows 继承卡片私有目录 ACL），发布失败清理临时文件。文件保留在卡片目录供本机诊断。Daemon 准备新更新作业前清理历史诊断文件：按修改时间保留最近 **8** 份 `.update-job-<规范小写 UUID>.json` 普通文件（同修改时间按文件名升序保留在前），只删除修改时间超过 **24 小时**、以前述规范文件名加 `.tmp.` 和随机后缀命名的普通临时文件（后缀为 8 位 ASCII 字母或数字，或 32 位小写十六进制）；清理失败只记固定警告日志，不阻止更新。外层任务退出时清理的是系统临时目录下的独立任务工作目录。
- 写入前检查：`operationId` 为小写 UUID、`targetVersion` 匹配 `[0-9A-Za-z._+-]{1,64}`（Unix 脚本显式校验）、卡片目录存在（Unix 还要求不是符号链接）、不存在受管更新标记（Unix `.work/managed-transaction`，Windows `.work/managed-upgrade`），且 `last-operation.json` 尚无相同 `operationId` 的记录。已存在同 ID 记录或受管标记时跳过写入；迟到失败不会覆盖较新的安装结果。

**失败监视优先级**：原 Daemon 在准备交接后按每秒一次的周期监视同一 `operationId`，命中以下任一条件即停止监视：

1. `last-operation.json` 含相同 `operationId` 且 `result` 为 `succeeded` 或 `failed` 的终态记录时优先采用并停止监视：`failed` 报告固定提示 `official installer failed; check local last-operation.json`，`succeeded` 不报告失败（即使存在外层失败文件）。
2. 否则 `.update-job-<operationId>.json` 通过 ≤4096 字节普通文件读取并成功解析，且 `operationId` 相同、`phase` 为 `job`、`result` 为 `failed` 时停止监视，报告固定提示 `update job failed; check local .update-job-<operationId>.json`。

监视报告不转发文件内任意错误正文；回调在 `UPDATE_PREPARED` 回执投递尝试之后执行失败结算（仅当该 `operationId` 仍是活动更新时生效），恢复原进程准入并上报 `UPDATE_FAILED`。更新失败、更新名额变化或 Daemon 关闭时停止监视。

## 运行时与能力引擎限额

| 子系统 | 关键限额与超时参数 |
| --- | --- |
| **Execution IPC** | 256 位随机内存 bearer；请求 ≤ **1 MiB**；`/v1/call` JSON 成功响应 ≤ **4 MiB**；转发 Studio 的 `EXECUTION_CALL` 同时最多 64 个；仅宿主 MCP 在曾就绪后有 **15 秒**断连授权宽限 |
| **本机 LSP** | 初始化默认 **180 秒**，单次查询最多 **180 秒**，父调用可提前取消；共享语言服务器默认空闲 **5 分钟**后回收；受管包下载 ≤ **1 GiB** |
| **宿主 MCP 与 `toolcli`** | 单服务连接/列表/调用共享超时默认 **120 秒**；`@path` / `--args` ≤ **1 MiB**；文本直出 ≤ **64 KiB**；大返回值落盘至 `<cwd>/.kk-studio/temp/<deploymentId>/<environmentId>/<entryId>/` |
| **文件、审批与 Journal** | `fs.write` / `fs.edit` 读取目标文件 ≤ **64 MiB**，写/编前 review ≤ **1 MiB**（构造阶段按预算早停，超限落盘前拒绝）；工具内联输出 ≤ **50 KiB / 2000 行**（preview head 4 KiB / tail 8 KiB），单次返回载荷受 `tool.maxOutputMib`（默认 **16 MiB**，范围 1–100 MiB，成功与失败路径统一执行）约束，Temp 单次捕获预算 **1 GiB**；调用记录 journal ≤ **1024** 项（未 ACK 退出记录不驱逐，满载拒新调用） |
| **文件读取与检索** | `fs.read` 打开后先复核文件身份与类型，再从该句柄读取；目录列举 ≤ **200000** 项 / **16 MiB** 名称缓冲、单页响应 ≤ **48 KiB**，非图片媒体按 `MaxOutputBytes + 1` 二次限读；`fs.find-files` 默认 **1000**、`fs.grep` 默认 **100**，两者上限 **100000**；检索按目录字典序流式遍历（单目录 ≤ **200000** 项、总计 ≤ **2000000** 项、活跃目录名缓冲 ≤ **32 MiB**、深度 ≤ **1024**；单 `.gitignore`/`info/exclude` ≤ **1 MiB**、合并 ≤ **4 MiB**、`.git` 指针/`commondir` ≤ **64 KiB**）；单行正则行缓冲 ≤ **4 MiB**，多行 `grep` 单文件 ≤ **64 MiB** |
| **Agent 上下文（`agent.context`）** | `builtinAgentsMdPaths` 必填，最多 16 个不同路径，每项最多 4096 个 UTF-16 代码单元，不含控制符，使用绝对路径或以 `~`、`$HOME`、`${HOME}` 指定主目录。只接受 `cwd`、`builtinAgentsMdPaths` 和可选布尔值 `skillsOnly`。`skillsOnly=true` 跳过所有规则。全局和项目规则单文件 ≤ 32 KiB，总 `detailsJson` ≤ 1 MiB |
| **原生进程监管** | macOS 为 Local Agent 和执行命令启用后代跟踪，辅助进程每 **200 ms** 通过 `sysctl` 采样登记后代（两次采样间脱离原 session 的双重 fork 不保证可观察）；Windows Job 排空预算 **2 秒**、辅助进程退出等待单次预算 **1 秒**，独立终止清理总预算 **4 秒** |
| **受管 Temp 配额** | 清单存于 `temp-manifest/`；每卡跨目录总配额 **2 GiB**（含预留与 `.part`）；发布 **72 小时**后停发新读租约；启动及每 **30 分钟**回收；墓碑保留 **7 天**；跨环境复制超时 **30 分钟** |
| **LocalAgent 探测与执行** | 运行时探测最多 4 路并发、每项 3 秒、响应 ≤ 8 KiB；模型、原生目录查询各 12 秒，响应分别 ≤ 128 KiB、2 MiB；`localAgent.maxConcurrentSessions` 默认 4，范围 1–128，越界返回 `VALIDATION_FAILED`；桥接单帧上限 8 MiB |
| **LocalAgent 桥接任务缓存** | 任务 ID 非空且 ≤ **256** UTF-8 字节；前台晋升元数据缓存与近期终态缓存各最多 **1024** 项；存活、前台缓存、终态缓存与淘汰标记四类身份合计最多 **65536** 个；模型名 ≤ **8 KiB**、报告与错误 ≤ **16 KiB**（均按字节首尾裁剪），标题与活动 ≤ **200** 码点 |
| **LocalAgent 账本** | 按本地运行 ID 持久化 `local-turns/<runId>.json`：最多 **128** 条记录、未 ACK 正文预算 **1 MiB**、单份元数据硬上限 **4 MiB**、非活跃保留 **24 小时**；单条工具输出入库裁剪 ≤ **16 KiB** 文本且不存图片 base64；`ATTACH(seal_if_unstarted)` 区分 `DEFINITIVE_REJECTION` / `SEALED` / `PRE_PROCESS_FAILURE` |

### 受控进程变量

[能力配置](../../server/platform/daemon-server/src/main/protocol/host_configuration.proto)按能力独立应用。Server 从环境所有者的资产中按环境绑定顺序取值，[组装配置](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/dto/DaemonConfigProtocolMapper.java)时只允许拼写完全相同的键覆盖。

| 能力 | 变量来源与生效边界 |
| --- | --- |
| `process.exec` v5 | `ProcessConfiguration.variables` 先取环境普通变量，后按顺序叠加技能包变量，后包覆盖前包。空消息清空自定义变量。Daemon 仅在内存保留成功配置；解码失败、未知字段或变量非法返回 `VALIDATION_FAILED`，字段 `variables`，不替换当前值 |
| `local-agent` v9 | 本能力配置控制并发。启动 Local 时与带执行身份的 Shell 一样取 `process.exec` 快照，另由 Daemon 设置 `KK_CLI` 和 `KK_CLI_SKILL`。Local 通过桥接启动消息的 `sessionEnv` 传给运行时，不写入 `plan`。变更不修改已启动的进程 |
| `mcp` v5 | 只下发启用的服务。每个 stdio 的 `env` 为普通变量叠加该服务私有变量，不合入技能包或其他服务变量。HTTP 使用自身 `headers`，不作进程变量合并 |

每份合并结果至多 64 项；键匹配 `[A-Za-z_][A-Za-z0-9_]*`，至多 256 字符，拒绝仅大小写不同的重复键。值至多 4096 个 UTF-16 代码单元，拒绝 ISO 控制符、U+2028、U+2029 和孤立代理项。以下保留名不区分大小写：前缀 `KK_`、`LD_`、`DYLD_`、`BASH_`，以及 `PATH`、`HOME`、`USERPROFILE`、`SYSTEMROOT`、`WINDIR`、`COMSPEC`、`PATHEXT`、`SHELL`、`SHELLOPTS`、`ENV`、`IFS`、`CDPATH`、`NODE_OPTIONS`、`NODE_PATH`、`PYTHONPATH`、`PYTHONHOME`、`JAVA_TOOL_OPTIONS`、`_JAVA_OPTIONS`、`JDK_JAVA_OPTIONS`、`RUBYOPT`、`PERL5OPT`。

### Linux 与 macOS 进程结算

[进程监督器](../../environment/internal/native/process_posix.go)在清理状态目录前保存退出结果。进程结算后再次 `Wait` 返回该结果的独立副本。等待进程范围清空时，最后一次等待结束后再检查一次成员状态，已退出的不报超时；仍未清空时不追加等待或发送信号。

### Windows 进程等待与终止

- Windows Job Object 没有温和停止信号，`Terminate(ctx, grace)` 忽略 `grace`：立即调用 `TerminateJobObject`（无 Job 句柄时强杀辅助进程）。
- 首次调用 `Terminate` 时若 `ctx` 已取消或超时，直接返回 `ctx.Err()` 且不启动清理；否则通过单次门闩启动唯一的共享后台清理，使用独立于调用方 `ctx` 的 **4 秒**总时限（2 秒 Job 排空 + 2×1 秒辅助进程等待）。
- 每个调用方只在自身 `ctx` 与共享清理完成之间等待：自身取消或超时仅返回 `ctx.Err()`，后台 Job 排空、辅助进程退出核验与句柄清理继续。后续并发或重试的 `Terminate` 汇入同一清理；清理完成后返回缓存的错误或 `nil`。
- `Wait(ctx)` 在辅助进程退出前、等待结算门闩时或按调用方 `ctx` 排空 Job 时，均可因 `ctx` 取消或超时返回 `ctx.Err()`；此类取消不写入收敛失败缓存，之后仍可重试 `Wait` 或执行 `Terminate`。非取消导致的 Job 排空失败记为 `ProcessScopeNotConvergedError`。
- `Wait` 与强制终止共用结算门闩串行修改状态与句柄；只有确认辅助进程退出且后台句柄监视协程退出后才关闭辅助进程句柄。未证明收敛时返回 `ProcessScopeNotConvergedError` 并保留状态目录。

### LocalAgent 桥接任务身份与终态去重

- 任务 ID 非空且不超过 **256** 个 UTF-8 字节，不合法的 ID 忽略对应任务事件。OAR `task_*` 事件中 `background` 非 `true` 或 `ambient` 为 `true` 且尚未跟踪的任务先进入晋升缓存：只存类型、标题、调用 ID、模型名与 `background`/`ambient` 标记，不存正文。晋升缓存满 **1024** 项时按最近写入顺序淘汰最旧项（刷新旧项移到最新），记入前台类淘汰标记；晋升后台时复用该元数据并移出晋升缓存。
- 终态任务移入终态缓存（每项只留 `kind`、`title`、`callId`、`model`、`status`，不含报告、错误、活动、计数与 `startedAt`），满 **1024** 项同样淘汰最旧项并记为终态类淘汰标记。已知终态和已淘汰终态的非重开更新、pi 结果与活动快照一律忽略，不补发 `job` 帧或回执。
- `stop_job` 总是先结清该 ID 的暂存预览，再按以下顺序处理：会话不支持 `stopTask` 返回 `unsupported`；ID 已是终态或带终态类淘汰标记（或任务表已清理）返回 `accepted`，不重发原生停止；存活任务不可停止时返回 `unsupported`；其余调用原生停止。
- 淘汰标记 ID 收到显式重开事件（`task_started` 或 `pending`/`running`/`paused` 状态的 `task_updated`），或被淘汰的前台 ID 收到 `background: true` 事件时，删除淘汰标记并重新接纳：过期终态经显式重开成为存活任务；过期前台任务转为后台后成为存活任务，仍为前台或 `ambient` 则重新进入晋升缓存。已淘汰的标题等元数据不恢复，未提供的字段用默认值或事件自带值；完成时正常产生一次回执。其余迟到事件忽略。
- 存活、前台缓存、终态缓存与淘汰标记合计身份数达 **65536** 时，新身份删除最老的淘汰标记后接纳（被删标记立即失效，该旧 ID 之后到达的事件按未见过的身份处理）；没有可回收标记时忽略新身份。以上情况都不抛错，不中断会话，已有 ID 的更新与定稿照常完成。
- 存活任务按进入存活表的顺序排列（未被淘汰的终态重开保留原顺序；被淘汰后重新接纳按新顺序排列）。会话结束顺序固定为：停止原生事件观察并释放收敛定时器 → 结清全部暂存预览（采用暂存的终态，不再等待回执）→ 按存活顺序把剩余存活任务定稿为 `CANCELLED`（结束原因为 `aborted`）或 `UNKNOWN`（其余结束原因）→ 清空任务缓存与定时器 → 关闭当前步骤 → 发出 `ended`。

## 授权、调用与恢复

业务身份在 Protobuf 中使用正 `int64`，在 JSON 参数及 CLI 中使用规范正十进制字符串。`ExecutionIdentity` 包含 `execution_id`、`control_id` 和冻结的绝对 `cwd`。Server 下发执行身份时，仅在执行主体拥有环境时设置 `environment_owner`；Daemon 转发调用不携带该标记。进程实例、路由代次、请求键及本机句柄不是业务身份。通用 `Envelope.invocation_id` 仍是字符串，按消息种类校验。

- 同一控制连接的 `GrantUpdate.sequence` 必须严格递增。先处理过期和显式撤销，再应用新授权。相同授权键的 `bindingEpoch` 改变时先撤销原授权。每次授予或续期从本机接收时起有效 10 分钟。
- Execution IPC 只接受 `POST /v1/call` 和 `POST /v1/exec`，其他路径或方法返回 404。句柄无效返回 401。请求体只能有一个符合结构的 JSON 值，未知字段或超限返回 400。`/v1/call` 参数错误返回 400，禁止操作 403，不支持 501，MCP 授权不可用 503，可展示诊断（含响应超限）422，其他内部错误 500。
- `/v1/exec` 要求非空 `target`、`workdir` 和首项非空的 `argv`。HTTP 200 仅表示开始返回 NDJSON，`stdout` 和 `stderr` 分块使用无填充标准 Base64，最后用 `done` 报告结果。单帧写入限时 10 秒，撤权后不再交付已取得的退出证据。
- [ExecutionCall.operation](../../server/platform/daemon-server/src/main/protocol/host.proto) 使用固定操作名，不能从命令路径直接拼接。例如 [Go 命令表](../../environment/internal/executionipc/studio_operations.go) 将 `kk-cli thread history list` 映射为 `thread.history`，[Java 协议表](../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java) 要求 `READ`。通用 CLI 参数为可选主体（如有，必在首位），其后是 `--name` 和值成对出现。`--json` 只影响本地输出；内部传输、跨环境控制和 MCP 有各自参数校验。Server 按活跃执行查找并复核来源环境、控制 ID、cwd，再用执行主体的业务权限处理；内部 `env.cp` / `env.exec` 的 `not-started` 回执按来源执行和原操作对账，不重新发起操作。

### 原子调用回放

`runtime-invocations.json` 按调用 ID 记录状态。[回放逻辑](../../environment/internal/runtime/runtime_invoke.go)按下表从上到下判断已登记的调用，终态正文和进程退出是两份证据。

| 日志与进程状态 | 恢复查询或同 ID 重发的结果 |
| --- | --- |
| 本进程写入终态失败，或重启后仍为运行中、缺少终态正文 | `RECOVER_NOT_FOUND`；有未确认退出证据时再补发 `EXECUTION_EXITED` |
| 当前进程仍在执行 | `STARTED`，标记为回放 |
| 有可重放终态 | 先重发终态，有退出证据再发 `EXECUTION_EXITED` |

终态写入失败时，即使原始日志仍显示运行中，也不能再报告 `STARTED` 或重新执行。无需重启即可在重连后观察到这一差别，见[终态写入失败回归](../../environment/internal/runtime/invocation_test.go)。

### 跨环境操作回执

[回执处理器](../../environment/internal/transport/env_operation_receipt.go)要求环境匹配且连接已 `READY`，按来源执行 ID、控制 ID 和操作 ID 在 `EXEC` 或 `COPY` 对应的存储中查询，回复发送默认限时 **2 秒**。[请求校验](../../environment/internal/protocol/env_operation_receipt.go)要求 `request_id` 为 UUID，每批 1–32 项，三个业务编号均为正数，操作 ID 不重复；`settle_operation_ids` 只能是不含重复项的本批操作 ID 子集。

- 默认只读。无证据返回 `UNKNOWN`，不阻止后续启动。
- [Server 操作账本](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlEnvOperationLedger.java)仅在来源执行已失效或登记后达到启动期限（`EXEC` **45 秒**，`COPY` **30 分 50 秒**）时列入结算名单。名单内仍优先返回已有证据；确认从未接纳时以 `NOT_STARTED` 阻止迟到启动。不能确认时不把未知改判为未启动。见[查询与结算测试](../../environment/internal/transport/env_operation_receipt_test.go)。

## 本机语言服务

`lsp` 能力只控制本机调用准入。`kk-cli lsp list` 无需参数，返回语言服务器 ID、后缀、来源、版本、状态和原因；状态为 `AVAILABLE`、`NOT_INSTALLED` 或 `UNAVAILABLE`。`install`、`uninstall` 接受目录中的单个服务 ID，不接受可执行文件或下载 URL。Daemon 选择当前平台在本机清单中固定的资产，校验散列后原子发布到 `<card>/lsp/<serverId>/<sha256>/`。没有安装计划或可信运行时依赖时不会任意选择 PATH 中的语言服务器。已可用时安装不作更改；受管安装损坏时报告错误，不静默回退。卸载要求 `environment_owner`，不删除系统工具；查询、启动或旧池仍在使用时可能返回 `LSP_IN_USE`。

`goto-definition`、`workspace-symbols`、`java-decompile` 用宿主文件路径定位语言服务器。CLI 把相对路径按调用者的当前目录转成绝对路径；Java 反编译目标可以是 `jdt://` URI，文件目标同样在 CLI 端解析。定位的行列从 1 开始。列表和查询要求 `READ`，安装和卸载要求 `MANAGE_RESOURCE`。Daemon 每次通过 Server 的 `cli.capabilities` 核验操作权限，实际查询在本机执行，不读取 IDE 草稿。

受管 TypeScript 服务固定使用发行包内的 SDK，设置 `tsserver.useSyntaxServer="never"`。首次跨文件定位由完整语义进程处理，无需先打开被引用文件；大项目首次查询可能需要等待项目加载，仍受查询时限约束。

定位前按磁盘内容刷新当前客户端已打开的文档，不以大小和修改时间相同判定内容未变。受管 `clangd` 检测到其他已打开文档变更或删除后，下一次定位前仅重开需要刷新的查询目标；工作区符号查询不会清除该标记。若刷新失败或在途定位结果已过期，返回错误，不用新文本解释旧坐标。

### 查询取消与进程退出

[语言服务器客户端](../../environment/internal/lsp/client.go)区分三种结束原因：

- 在途请求取消或超时时，`$/cancelRequest` 使用原请求 ID，不取消其他并发查询。
- 显式 `Stop` 先发出停止信号；随后观察到的进程退出只推进清理，不把等待者收到的 `LSP client stopped` 改成退出码。
- 先观察到外部退出时，保存一次 `Wait` 的结果，再关闭 `exitSignal` 通知所有等待者和共享池。并发请求及稍后处理该退出的请求读到相同的退出码。池要等旧实例清理完成再启动替代进程，见[退出并发测试](../../environment/internal/lsp/client_stop_barrier_test.go)。

## 宿主路径与目录浏览

Server 按目标 Daemon 在 `READY` 中报告的操作系统校验 `workdir`，不按 Server 本机文件系统解析。`workdir` 最多 2048 个 UTF-16 代码单元，不接受首尾空白、控制符或未展开的主目录与环境变量占位符。Linux、macOS 和 WSL 需要 `/` 开头；Windows 需要带根盘符或含服务器与共享名的 UNC，不接受 `C:dir` 或 `\dir` 等相对形式，校验后统一 Windows 分隔符为 `/`。存在性、目录类型与可读性由宿主验证。

`host.directories` 仅列目录元数据，不读普通文件或执行命令。`path` 为空时从 Daemon 服务账号主目录开始，否则须是合法绝对宿主路径；Windows 禁止设备命名空间及任意 UNC 服务器，只允许主目录同一 UNC 卷。`after` 是上一页最后一个子目录名，不是路径；通过 Server 分页时须同时提供 `path`。按名称字典序返回至多 64 个实际子目录（不列符号链接为子目录），结果含 `path`、`parent`、`roots`、`directories` 和 `hasMore`。这不是 Shell 或 IDE 的文件访问边界。

## 托管工作区

`host.workspace` 能力版本为 5，只供 Server 内部使用。调用固定到获准环境的 READY 实例；跨节点时由持有连接的节点复核实例。`sessionId` 和公开 `threadId` 为规范正十进制字符串。裸仓库在 `<card>/workspaces/<sessionId>/repo.git`，工作目录在 `<card>/workspaces/<sessionId>/threads/<threadId>/`。请求不接受自选仓库或工作目录。

| 操作 | 约束与结果 |
| --- | --- |
| `AVAILABLE` | 探测 Git，超时 10 秒；不创建目录 |
| `PREPARE`、`FORK` | 准备托管目录或按指定版本分叉；返回实际绝对路径与提交 ID |
| `DELETE_MANAGED` | 仅接受 `op`、`sessionId`、`threadId`、布尔 `lastSession`，成功返回空对象；不用于现有目录（`EXISTING`） |
| `INSPECT` | 返回目录、当前提交或不可用原因；检查不修复文件 |
| `SNAPSHOT` | 用 `operationId`（规范 UUID）识别重放；文件无变化时复用提交 |
| `ARM_REBUILD` | 返回有效期 2 分钟的一次性 UUID `ticket`。每个 Manager 最多保留 1024 个待用票据。同一会话与分支的新票据替换旧票据，Daemon 重启后全部失效 |
| `REBUILD` | 必须携带此目标的 `ticket`；在会话锁内消费票据并复核损坏原因，保留当前文件并建立无父提交的新基线。过期、已撤销或已消费的票据返回 `WORKSPACE_REBUILD_TICKET` |
| `FENCE_REBUILD` | 在同一会话锁内撤销目标未消费的票据。成功返回空对象，表示旧票据对应的重建已退出或不能再进入 |
| `MERGE_BASE` | 仅显式 `commit: null` 表示无共同祖先；字段缺失不是有效答复 |
| `DIFF`、`READ` | 差异最多 20,000 项，单次读取至多 512 KiB；空文件返回空 Base64 字符串，材料缺失与提交失效分别报告 |

除探测外，查询超时 15 秒，写操作超时 25 秒。Daemon 参数上限 64 KiB，结果详情上限 768 KiB（还受请求的 `max_output_bytes` 限制）。读取只接受不超过 4096 UTF-8 字节的相对路径，拒绝空段、`.`、`..`、反斜杠、控制字符、Git 元数据与敏感文件。宿主错误采用稳定原因码，不返回 Git 标准错误或未授权路径。

`FORK` 创建工作目录失败时，仅在目标目录、分支和残留 Git 管理目录均不存在，且归属标记的内容和文件身份仍与本次创建一致时删除标记。部分创建的文件不接管也不删除。

### 托管目录删除

[删除操作](../../environment/internal/workspace/delete.go)按会话串行。根或会话目录缺失视为已完成；非整会话删除时，工作树、管理登记、归属标记和分支引用全部不存在也算成功。部分残留不能按成功重放。

- 复核目录、裸仓库、归属标记、索引完整性、工作树及管理登记。元数据链接、工作树锁、索引或引用锁、任何未提交、未跟踪或被忽略的文件都阻止删除。卡片须满足 [IDE 空闲检查](../../environment/internal/ide/workspace_guard.go)：无视图或预留、无未收敛崩溃、共享草稿无脏文件、视图和恢复目录为空或不存在。参数非法返回 `INVALID_ARGUMENT`；进入 `DeleteManaged` 后只要清理未确认就返回 `WORKSPACE_CLEANUP_UNCONFIRMED`，保留请求以便复核。
- 持有 IDE 防新开视图的锁，撤销目标重建票据。`lastSession=false` 时不强制移除工作树，按原提交核对并删除分支引用，最后删标记。`true` 时还须确认没有其他工作树、管理登记或目标分支与快照之外的引用，复核会话目录身份和顶层条目后删除整个托管会话目录。多步文件操作不保证回滚。

### 快照发布与重放

[快照扫描](../../environment/internal/workspace/snapshot.go)跳过嵌套仓库、根下 `.workspace`、`.kk-studio/temp` 和指定构建、缓存目录。遇到敏感路径、不安全的链接或其他特殊文件则拒绝快照，不是跳过后继续。普通文件默认单个至多 **8 MiB**，合计至多 **256 MiB**；符号链接必须是能安全判定目标在工作区内的相对链接。

为什么已经有提交 ID 还不能确认成功？需要同步 Git 索引时，分支引用与索引文件分两步发布：

```mermaid
---
title: 索引发布
---
flowchart TD
  A["锁定索引并准备副本"] --> B["同一事务更新分支、操作映射<br>并创建待完成标记"]
  B --> C{"替换索引成功？"}
  C -->|否| D["核对引用后尝试回滚"]
  C -->|是| E["核对分支与映射后删除标记"]
```

标记 `refs/kk-studio/index-pending/<threadId>` 指向本次提交。回滚只撤销仍属于本次操作的引用；清除标记也要求分支和操作映射仍指向本次提交。无需同步索引时不创建标记，引用事务仍检查标记不存在。

**重放只读**：先读操作映射，再确认没有待完成标记，命中时重读映射并解析提交。不申请 Git 引用写锁，也不删除其他进程的锁。映射在两次读取间因回滚消失或改变时拒绝重放。若标记仍在，`INSPECT` 报 `REPOSITORY_UNAVAILABLE`，不得准备、重建或把操作映射当作成功回执。

**重建更新分支失败**：[重建逻辑](../../environment/internal/workspace/lifecycle.go)在独立于原请求取消的 **5 秒**窗口内重读分支。仍是旧值则返回原错误；已是本次新值则尝试按值回滚，仍返回失败；读失败或出现第三个值则报告结果不确定。见[发布中断、回滚与重放测试](../../environment/internal/workspace/publication_test.go)。

恢复前先停写并备份仓库、索引和工作目录，核实原有暂存与后续编辑；不能确认归属时保留现场，不重置索引或强删标记。

## 技能同步与发现

`agent.context` 与 `file` 的能力版本均为 6。技能同步使用 [file.proto](../../server/platform/daemon-server/src/main/protocol/file.proto) 的 `FileSkillGrant`，只授予 Server 的 Noise 公钥和一次性引用。浏览器上传、普通读写或复制授权不能用于安装技能。`FileOpen` 仅指定 `mode=skill-sync`，`FileReply.status=READY` 后按环境串行处理。

1. Daemon 持锁返回 `SkillInventory`。清单和计划均以 4 字节大端无符号长度开始，后接最多 4 MiB 的 protobuf，长度 0 表示空消息。
2. 只读查询直接发送 FIN，Daemon 不修改目录，仅回复 FIN。同步时 Server 发送 `SkillSyncPlan`，列出保留的 ID 及安装项（ID、名称、SHA-256、字节数），随后依次发送指定长度的 ZIP 和 FIN。**空计划会清空同步的技能包，不删除内置技能**。不完整的消息不是 FIN。
3. Daemon 删除不保留的目录，按包校验长度、摘要、路径、文件类型和清单。在临时目录解压后整目录替换 `<card>/skills/<packageId>/`（包 ID 为规范正十进制编号）。不同包不组成原子事务。失败清理临时目录，启动时再清理上次中断的暂存目录。更新和删除不等待任务停止，也不保留技能目录里的自建文件。
4. 同步结束返回当前清单和 FIN，失败时通过 `error_code` 及可确定的 `failed_id` 标识原因与包。Server 不接受未授权的安装项，要求本次需要的全部包大小和摘要匹配。

[ZIP 校验](../../environment/internal/skillstore/archive.go)：归档至多 40 MiB、4097 项，展开总量至多 32 MiB。根 `manifest.json` 至多 1 MiB，结构为 `{name,description,skills:[{name,description,path}]}`，拒绝未知字段。包名须与安装项相同且不能为 `builtin`。每包 1–128 个技能，名称不重复；第 i 项从 0 起，`path` 固定为 `skills/<i>/SKILL.md`，名称、描述须与文件元数据一致。各技能目录至多 512 项、16 MiB，文件路径至多 1024 字节、每段至多 255 字节，技能内相对路径最多 12 个 `/`。

[包目录](../../environment/internal/skillstore/catalog.go)由 `kk-cli skill list` 查询，先列 `builtin`，再列已安装包的名称与描述；指定包名返回技能名称、描述和绝对路径，未知包报错。内置技能位于 `<card>/builtin/kk-cli/SKILL.md`，不参与同步删除。

`agent.context` 返回 `skills` 和 `rules`。项目技能从 `<cwd>/.agents/skills/` 读取（最多 512 项、128 个技能，目录不存在视为空），不在此接口合并平台包。`SKILL.md` 最多 64 KiB，YAML 的 `name` 去首尾空白后为 1–128 个 Unicode 码点，不含控制符和换行；`description` 非空。

## 资源与 Temp 引用

Daemon 独占清单目录，在启动加载时清理 `.record-<编号>.part` 遗留的普通文件。编号是 `uint32` 的规范十进制表示，不接受前导零。近似名称和同名目录不按暂存文件移除。

`kk-cli` 将一次 MCP 调用的插件下载和内联结果作为一批交付。保存失败时释放本批未交付的条目，不重试工具，不按路径删除旧文件。仍被其他读取者持有或清理失败的条目留给后续回收；这不是跨进程崩溃的原子事务。

- **上传引用**：Daemon 工具上传使用 [`host.proto`](../../server/platform/daemon-server/src/main/protocol/host.proto) 中的 `ResourceUploadRequest` / `ResourceUploadTicket` / `ResourceUploadCommit`。`transfer_id` 是传输关联键；上传单 `upload_id` 是正 `int64`，工具结果 `ResourceContent` 引用它。`blob-upload:<正十进制上传单号>` 是从工具结果到持久化历史之间使用的临时引用，不是下载链接。
- **正式文件链接**：`resource://files/<fileToken>` 中的 `fileToken` 为规范小写 UUID，是读取凭据，不是数字 Blob ID。平台解析凭据后使用内部数字 Blob ID；对会话资源的普通访问仍按各入口验证权限。执行中的 `kk-cli resource download` 要求完整链接和有效执行，Server 核对文件凭据和 Blob 状态，将不超过 2 GiB 且符合卡片配额的原文件流式发布到冻结工作目录内的受管 Temp，不把对象存储地址返回给调用方。成功返回路径、媒体类型、字节数；不可用时先核查链接和执行状态。
- **临时文件回执**：`FileReadGrant.managed_entry_id` 与 `TempPublication.managed_entry_id` 是卡片内条目 UUID；`TempPublicationResult.receipt_id` 与 Temp 上传或状态查询成功时的 `FileReply.receipt_id` 是 Studio 发布回执（`temp_upload.id`，正 `int64`）。二者不可互换；缺回执不表示宿主尚未写入。只有持有相应读取 Grant 才能通过文件流读取条目。

## 视图发布与恢复

`ide` v7 的 [IdeCommand](../../server/platform/daemon-server/src/main/protocol/ide.proto) 仅 `OPEN_VIEW` 和 `RECOVERY` 必须携带正 `actor_id`，由 Server 从登录身份取得；其余动作禁止携带。`RECOVERY` 独占 `recovery` 请求，不依赖原视图仍在线，不复用其 ID 打开编辑器。

[恢复请求](../../environment/internal/ide/recovery.go)按卡片与用户隔离。`key`、`cursor` 各至多 64 字节，`version` 至多 36 字节。读取和删除要求空游标、列表中的文件键（`<viewId>.json` 或 `.<viewId>.prior`）及匹配的规范 UUID 版本；记录不可用、归属不符、版本变化或越界返回 `UNAVAILABLE`。

| 操作 | 约束与结果 |
| --- | --- |
| 列表 | `key`、`version` 为空，`document=offset=0`，`delete=false`。从 `cursor` 之后按文件名升序列至多 64 条 `{key,version,created_at,complete,documents}`，跳过不可读或不匹配记录。满页返回末键作续页游标 |
| 读取 | `delete=false`，`document` 从 0 起且小于文档数，字节 `offset` 从 0 至正文长度（含）。返回 `path`、至多 256 KiB 的 `content` 和 `more`；按实际字节数推进，跨块流式解码 UTF-8 |
| 删除 | `delete=true`，`document=offset=0`。与备份发布串行，核对版本后删除整份选中记录，不删除另一代或项目文件 |

[新建视图](../../environment/internal/ide/view_open.go)先写 `<viewId>.code-workspace`；未指定目录时文件夹列表为空，不替换成宿主主目录。并发启动者共享启动过程；迟醒的等待者可能取得后来启动的有效会话。新建和恢复都在取得会话后、注册前复核崩溃计数，并固定到该会话的进程代次，不为注册另启进程或接入替代进程。注册回执必须是打开状态，绑定代次和工作区文件路径均匹配。发布前在锁内再次检查崩溃计数和当前 code-server 进程代次，即使退出回调尚未到达也不能发布已失效的会话。

- **注册失败**：发现换代返回 `BUSY`；同代无注册错误但回执不符返回 `CLEANUP_FAILED`。仅在原进程仍有效时尝试丢弃式关闭。若清理返回时崩溃计数已变，以崩溃恢复结果为准：恢复完成且清理已确认时保留工作区描述文件供草稿恢复，不因迟到的失败重建关闭记录；恢复仍在进行或未确认清理时保留关闭中记录并发出 `cleanup-failed`。
- **恢复应答丢失**：查原生登记表，要求进程未换代、视图 ID 相同、状态打开且路径相符。新绑定代次可按当前视图状态提交，旧代次则取消待切换状态并返回注册错误。无法确认时标为关闭中且清理失败，发出 `cleanup-failed`。见[注册和重绑竞态测试](../../environment/internal/ide/service_test.go)。

[文件树刷新](../../environment/internal/ide/service_refresh.go)只处理已连接且打开的视图根目录内的绝对路径；无根目录的视图不匹配。按视图 ID、绑定代次、已确认目录去重，最多待处理 256 项，队满跳过。首项出队后收集 **100 毫秒**，逐项复核视图状态、代次与目录，单次请求限时 **2 秒**。刷新不保证送达，不能作为写入回执。

## 受管 IDE 的共享文档宿主接口

这是 Daemon 与受管 code-server 间的内部接口。`KK_STUDIO_IDE_BRIDGE_DOCUMENTS_TOKEN` 仅由受管主进程取得，启动时从环境移除，通过管理 IPC 传给服务端；不下发给浏览器、扩展或项目子进程。它与扩展 Bridge 凭据不能互用。管理端用该独立 Bearer 凭据通过本机 Bridge 的 `/bridge/documents?viewId=UUID&bindingEpoch=N` 开 WebSocket；浏览器请求不受理。Daemon 核对真实受管视图、正绑定代次、租期和 code-server 会话代次，撤权、释放或换代终止连接。单条 UTF-8 文本 JSON 消息最多 16 MiB，慢订阅连接被关闭，断开不丢草稿。

草稿按卡片和规范绝对文件路径存于 `<card>/ide/documents/`，状态存储上限 64 MiB。文件须为普通 UTF-8（可含 BOM，正文不含 BOM，保存保留），原始字节至多 2 MiB；私有 Daemon 数据目录不可访问。`open` 建立订阅，`list` 列脏文件，`close` 仅取消订阅。`edit` 提交基准 `revision`、UTF-16 半开区间编辑和改后全文，校验一致并持久化后才应答和通知其他订阅者。`save` 要求精确 `revision`；`revert` 还需 `disk` 返回的原始字节 SHA-256。基准过期或磁盘变化返回 `STALE` / `DISK_CHANGED`，不静默覆盖；无法确认提交时返回 `UNCERTAIN`。`revision` 为正十进制版本，不是业务 ID。

Windows 保存使用 NTFS 同目录暂存文件。写入正文前，Daemon 必须读回并核对暂存文件和目标文件的安全描述符。目标使用受保护的 DACL 时，必要时仅在新建的空暂存文件上显式设置该 DACL。权限不足或复核不一致时拒绝保存，不改原文件权限。

## 开发与跨语言验证

本机需安装 Go `1.27.4`。`check-generated.sh` 逐字节比对生成的 Go 文件，包括版本头。`PATH` 中的工具须与 Daemon CI 一致：[`protoc` 36.1](../../.github/actions/protoc/action.yml)（生成文件头为 `v7.36.1`）和 [`protoc-gen-go` v1.36.12](../../.github/workflows/daemon-ci.yml)。Java 构建使用的 `protoc` 版本由 Maven 单独指定。

```sh
# 协议生成与一致性校验（仓库根目录）
environment/scripts/generate-protocol.sh
environment/scripts/check-generated.sh

# Go 静态检查与单测
(cd environment && go vet ./... && CGO_ENABLED=0 go test ./...)

# IDE 扩展宿主单测
node --test environment/ide-extension/extension.test.cjs
```

Java 与 Go 跨语言 Noise Mux 及 IDE 互通测试（需 JDK 21）：

```sh
(
  set -e
  export JAVA_HOME="${JAVA_HOME_21:-$JAVA_HOME}"
  peer_dir=$(mktemp -d)
  trap 'rm -f "$peer_dir/peer"; rmdir "$peer_dir"' EXIT
  (cd environment && CGO_ENABLED=0 go test -c ./internal/transport -o "$peer_dir/peer")
  IDE_MUX_TEST_PEER="$peer_dir/peer" mvn -f server/pom.xml -q -pl platform/daemon-server -am \
    -Dtest=GoldenTest,SessionTest,SessionRevisionTest,SessionWireTest,ControlProtocolCodecTest,MuxIdeCrossLanguageTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
)
```

### 发行归档与发布门禁

1. 修改 Daemon 或影响其行为的共享模块、依赖、打包配置时升级项目版本。[Daemon CI](../../.github/workflows/daemon-ci.yml) 从根 POM 取版本，按平台[准备归档](../../scripts/daemon/prepare-release.sh)、验摘要并在对应主机做烟测。暂存产物按提交 SHA 命名，保留 30 天。
2. 合入 `main` 后，确认同一提交的 `docker-publish` 推送工作流与镜像构建推送任务成功。正式推送匹配版本的 `v<version>` 标签才触发发布，手动触发只核对。[发布工作流](../../.github/workflows/daemon-release.yml)核实标签指向 `main` 历史中的提交，复用该提交的归档，不重新构建。
3. 每个平台的暂存目录必须恰有 `kk-cli-<tag>-<os>-<arch>` 对应的 `.tar.gz`、`.tar.gz.sha256`、`.json` 和 `LICENSE`、`THIRD_PARTY_NOTICES`。元数据中的标签、提交、归档名和摘要须匹配。发布后核对 GitHub Release 的各平台归档和校验文件，不覆盖既有版本资产。

## 后台 shell 登记限额

Server 在登记后台 shell 时，计入 READY 和 RUNNING：每 Thread 上限 16 个，每 Environment 的准入阈值为 32 个。两个值统一定义在 `ShellJobLimits`。32 为 Daemon 默认 64 个并发调用名额的一半，为前台调用留出余量；后台与前台仍共享 Daemon 的实际准入。

线程计数在 Thread 行锁内精确执行。环境计数使用未结束行的部分索引，不额外加锁，允许并发登记短暂超额。超限不登记任务，分别返回类型化 `THREAD_LIMIT` 或 `ENVIRONMENT_LIMIT`，不让任务因登记名额不足长期停在 READY。

## read 文本窗口

`fs.read` 内部能力只收绝对路径；Server 先按工作目录解析模型提供的相对路径。文本默认 200 行、最多 2000 行，正文最多 51200 个 UTF-8 字节，不计行号、元数据和行分隔符，不拆码点。长行通过 `column_offset` 续读；截断原因是 `line_limit` 或 `byte_limit`，尾部 `Next: offset=N`（必要时含 `column_offset=M`）给出精确参数。目录续读同样使用 `Next: offset=N`。

## 文件检索参数与完整性

`fs.grep` 的内容模式为 `pattern`，文件过滤为 `include`；`fs.find-files` 的文件模式为 `pattern`。文件模式按 doublestar 匹配，不含 `/` 的模式匹配任意深度的文件名，去掉前导 `./`，前导 `!` 表示排除。目录搜索未检查的文件与无法读取的目录在结果末尾 `Not searched` 按原因计数，各列最多 10 个路径样本，二进制仅给数量。`grep` 达到 `limit` 提示可能仍有匹配；`find` 确认结果数超过 `limit` 时提示截断，可缩小范围或提高上限；超时（`TIMED_OUT`）或触发遍历与忽略文件预算（`BUDGET_EXCEEDED`）保留已收集结果并标记不完整，超大检索输出直接流式落盘至受管 Temp。单行正则扫描超时造成的读取中断不算行尾，不将未读完的行作为完整匹配返回。

- **特殊文件与打开方式**：搜索根经符号链接解析后必须是目录或普通文件，否则返回 `INVALID_ARGUMENT`（错误消息 `path is not a regular file`，工具未执行）。遍历中非普通文件（FIFO、套接字、设备等）不打开、不进入结果，计入 `Not searched` 的 `unreadable` 计数与样本。文件与目录打开均不阻塞、不跟随符号链接（目录还要求目录类型），打开后按句柄复核为普通文件才读取；非普通句柄立即关闭并返回非普通文件错误，既不会阻塞等待 FIFO 写端，也不会跟随打开前被调包的符号链接。
- **忽略与仓库元数据文件的符号链接**：`.gitignore` 与 git 一致不跟随符号链接，只直接读取普通文件本身（链接或非普通文件不读取）；`info/exclude`、`.git` 指针与 `commondir` 与 git 一致跟随符号链接，先解析链接目标再按普通文件、非阻塞打开复核与各自大小上限读取。
- **扫描中发现后类型变化**：目录搜索打开非普通文件时跳过并计入 `unreadable`（`grep` 与 `find` 的发现阶段非普通条目同样计入）；直接指定单文件的 `grep` 遇到非普通文件返回上述 `INVALID_ARGUMENT`。若调用已取消则优先返回 `CANCELLED`；超时按 `TIMED_OUT` 保留结果。已获取的文件读租约在成功和失败路径均释放。
- **多行 `grep`**：CRLF 先归一为 LF，在单文件 ≤64 MiB 解码缓冲上用 RE2 一次枚举最多 `limit` 个正则匹配（`limit=0` 不限）。CR、LF、CRLF 均为换行（CRLF 算一个换行），按行去重输出（同一行或已覆盖行区间不重复输出），行尾匹配摘要偏移按 UTF-8 边界截取。匹配枚举前后、每个匹配前及单匹配逐行展开过程中都检查调用上下文：取消立即失败且不交付部分结果；超时停止扫描并返回已收集结果及超时/不完整标记。

## 文件修改

`edit` 的每个替换针对调用前原文；无匹配、重复匹配（未启用 `replace_all`）、重叠或任一校验失败均整批不写，全部无有效变化也报错。匹配时 CRLF、CR、LF 统一为 LF，未修改字节保持原样；混合换行文件按顺序复用被替换区域消耗的换行符，额外插入的换行使用 LF。编码和 BOM 不变，替换文本保留解码丢失时附警示。

`write` 接收完整正文并保持传入换行；原 BOM 及其编码优先，否则内容声明决定编码，无声明为 UTF-8。已有非 UTF-8 声明必须保留或显式替换。末段符号链接拒绝；`edit` 修改解析后的真实文件。两者审批展示真实差异并校验 SHA-256，独立调用顺序执行，不构成跨调用事务。

## 本地运行控制

只有 `answer` 和 `steer` 可设 `receipt_only=true`。其他操作带此标志时，在查询运行前返回 `INVALID_REQUEST`。

通过请求校验的 `abort`、`answer`、`approve`、`steer`、`stop_job` 按 `run_id` 和 `execution_id` 查找执行，不匹配返回 `UNKNOWN_EXECUTION`。`answer_json` 最多 16 KiB，必须能解析且 `kind` 为 `answered` 或 `declined`，否则在派发前返回 `INVALID_ANSWER`。追加输入不得全为空白，最多 16 KiB；任务 ID 非空，最多 256 字节，参数不符返回 `INVALID_INPUT`。

终态快照不再携带待答问题。运行结束前，未收到 `stop_job` 回执本身不会触发强停。收到终帧后若桥接进程仍无响应，Daemon 在 20 秒后请求终止，保留已收到的终态。

1. 每次运行按 `request_id` 去重，摘要不计 `receipt_only`。同 ID 不同内容返回 `REQUEST_CONFLICT`，正在准备或投递返回 `DELIVERY_PENDING`，已完成则返回已记录的错误码与回执。只查回执且未命中时，活动运行返回 `DELIVERY_UNKNOWN`，非活动返回 `NOT_ACTIVE`，不派发命令。
2. 新控制只接受活动运行。追加输入要求原 Daemon 实例；问卷 ID 必须匹配当前问题（`STALE_QUESTION`），同一问题不得重复提交（`ANSWER_ALREADY_SUBMITTED`）。已记录和准备中的请求合计上限 32，`abort` 可用第 33 个名额，超限返回 `CAPACITY`。
3. Daemon 先持久化投递意图，再释放服务锁调用原生进程，最后持锁保存结果。日志不可用返回 `JOURNAL_UNAVAILABLE`，不能据此推断命令未到达。

`approve` 不适用以上编号规则：它不登记回执，也不占用请求名额，直接交给活动运行，非活动返回 `NOT_ACTIVE`。审批 ID 须为 1–256 字节，原因最多 4 KiB，决定只能是允许或拒绝，否则返回 `INVALID_INPUT`。桥接程序不复用审批 ID，因此重复发送只会得到该请求已关闭的结果。

## 本地日志持久化与背压

每次运行的 `local-turns/<runId>.json` 保存格式号 1、游标、终止与退出事实、控制回执及 Temp 持有关系，不包含事件正文。正文使用 `<runId>.events.<段号>`，每段最多 16 帧；每条记录为小端长度（4 字节）、游标（8 字节）、CRC32（4 字节）及 protobuf 正文。

每帧先追加并 `fsync` 事件文件，再以私有文件原子写入流程（临时文件 `fsync`、关闭、重命名）发布元数据；二者成功后才通知订阅者。该流程不额外承诺目录 `fsync` 所覆盖的断电保证。写入或清理失败会关闭该日志的准入、ACK 与交付，重启前不使用不确定状态。并发会话名额只统计当前 Daemon 正在监管的运行；已结束、随 Daemon 崩溃中断或无法确认进程退出的运行，记录仍在保留窗口内但不占名额。

内存事件预算为 1 MiB，超出后前移 floor。落盘删除整段，因此磁盘额外保留至多一个含已裁剪帧的边界段；段数及正文大小有界。ACK 立即推进内存游标并唤醒生产者，不单独重写元数据；下次持久化同时保存其进度。重连以 Server 已提交游标为准，早于 floor 的请求得到 `TRIMMED`。

消费方停滞时，最多等待一次 2 秒宽限；只有在 ACK 未前移且宽限实际到期后才标记宽限用尽。其他记录写入或控制回执的通知只唤醒检查，不提前消耗或重置截止时间。ACK 前移后，从新的停滞起点重新计时；宽限用尽后直接裁剪，直到 ACK 再次前移。离线不会为每个新帧重新等待，也不因事件体裁剪而结束执行。终止、退出及请求回执独立保留，不参与正文裁剪；终止事实的消息最多保留 4 KiB UTF-8，正常终止帧的事件流保留原始终止正文，若桥接 `ended` 帧的 `outcome` 不可解析或 `kind` 为空，则终止事实与事件流均写入合成的 `local_protocol_error` 失败 `ended` 帧。

恢复只读取元数据承诺的连续游标范围。尾部不完整、校验失败或超出元数据 Last 的记录被截断；承诺范围内损坏或缺段时舍弃该范围并推进 floor 至 Last，报告 `TRIMMED`，不拼接损坏两侧。元数据中的终止、退出事实仍然有效。孤立事件文件及已过期记录的事件文件随启动清理或记录删除一起移除。恢复时检查私有权限并拒绝符号链接。

Daemon 被强制终止后重新启动时，日志中仍在进行的运行不可能再产生事件，因此为其追加一条 `runtime_exited` 失败结束帧；没有观察到进程退出，退出事实保持未确认，由用户在 Studio 中决定是否放弃等待。Daemon 自行上报的结束帧与桥接帧格式相同，占用下一个序号。

元数据格式号不是当前格式、字段未知、无法读取或权限错误时显式报错，不会删除或改写记录。

## 参考文档

- [Mux](../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则

---

上级：[运行时与宿主能力设计](runtime-and-capabilities.md) · [Environment](README.md) · [系统设计](../system-design.md)
