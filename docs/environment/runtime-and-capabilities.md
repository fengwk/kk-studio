# 运行时与宿主能力设计

同一台主机可以运行多张环境卡片。每张卡片有自己的 Daemon 和到 Server 的连接。Server 决定启用哪些能力、向谁授权，Daemon 在主机上检查授权、执行操作并报告结果。

```mermaid
---
title: 运行时协作
---
flowchart TD
  CLI["cmd/kk-cli 入口装配"] --> Card["card · config · update<br>卡片双锁与升级"]
  CLI --> Transport["transport<br>Noise Mux · Relay / P2P"]
  CLI --> IDE["ide<br>受管 code-server 网关"]
  IDE --> Transport
  Transport --> Cap["capability · runtime<br>能力注册 · 协商 · Grant"]
  Transport --> Local["localagent · temp<br>原生 Agent · 受管临时文件"]
  Cap --> Engines["coding · lsp · hostmcp<br>工作区与代码能力引擎"]
  Engines --> Base["mux · native · executionipc<br>textcodec · toolcli · uuid"]
  Local --> Base
```

## 卡片隔离与双重锁

- **卡片目录隔离**：每张卡片按 `deploymentId.environmentId` 存储元数据、注册凭据与受管文件，两个部署的同号环境不会使用同一目录。安装脚本使用完整选择器；经 Daemon 查找名称或数字时，如有歧义也改用完整选择器。目录隔离不等于权限隔离：同一系统账号下的 Daemon 仍可访问相同的工作目录。
- **双重文件锁**：外层操作锁串行保护同一卡片根目录下各卡片的安装、更新、绑定与卸载操作；单卡运行锁由常驻守护进程全程持有，防止并发绑定或离线恢复与运行中进程冲突。

## 控制会话、能力装配与对等流

Daemon 用绑定凭据向 Server 注册，收到基础配置后报告 `READY`。Server 再打开 `capabilities` 流，从 Daemon 上报的能力中选出版本匹配且符合条件的项目。Daemon 确认后，Server 下发能力配置并重发有效授权。排查单项工具不可用时，先看协商结果和配置诊断。

- **动态能力装配**：Daemon 启动时注册原子能力和 `file`、`exec`、`local-agent`、`lsp`、`mcp` 协议级能力；仅在检测到本机已安装的受管 code-server 构建时才注册 `ide` 能力。
- **基础配置**：Daemon 在本机缓存代理地址与共享 Bash 路径。初始化时 Server 下发的基础配置版本低于缓存版本会导致初始化失败；初始化完成后忽略较低版本，同版本只确认。应用新版本时先准备资源，再原子写入私有缓存，成功后才发布资源并更新状态。缓存写入失败返回 `PERSIST_FAILED`，放弃新资源。发布失败属于致命错误。
- **能力配置**：宿主 MCP 与 Local Agent 各自通过能力流独立校验并应用配置。LSP 只有启用协商，不接收 Server 下发的语言服务器配置。单项配置错误只保留该项已生效的配置并返回错误字段，不影响其余能力。同一进程重连后跳过已成功应用的相同配置，失败项允许重新应用。

浏览器传文件或使用 IDE 实时数据时，先通过 Server 中继，再按策略尝试直连。两条路线都由目标 Daemon 检查连接授权和具体操作或视图的授权。注册、授权和能力调用仍走 Server 连接。

### 断线恢复

控制连接断开时，Daemon 清空该连接的授权并关闭关联的对等会话。普通网络故障会触发退避重连，重新注册并协商能力。注册被拒时停止重连，先检查绑定的 Studio、部署选择器及控制协议版本。

连接恢复只解决后续请求的传输。跨环境 `exec` 与 `file` 收到开流确认，仍不能据此判断命令已启动或文件已写入。目标实例不符时拒绝开流；操作中断线或被撤权，须向原实例查询回执，不能将结果未知的操作自动重放到新实例。

回执查询默认只读：Daemon 返回已有证据，没有证据则返回 `UNKNOWN`，不写入状态。原发起执行在该回合中失效，或自登记起已达到启动期限时，Server 才将操作列入 `settle_operation_ids`，不发起该操作。`EXEC` 的启动期限为 45 秒，`COPY` 为 30 分 50 秒。对名单内的操作，Daemon 仍返回已有证据；若能确定从未接纳该操作，则记录 `NOT_STARTED`，即使授权仍有效也拒绝后续启动。

## Execution IPC 本地边界

- **受控句柄注入**：对于携带执行身份的 `shell` 与 Local Agent 回合，Daemon 在内存中签发随机高强度短期句柄并冻结绝对工作目录，向子进程注入本机回环地址与句柄并将 `kk-cli` 置于 `PATH` 首位。
- **调用路由与权限**：`kk-cli lsp` 与宿主 `kk-cli mcp` 请求在本机处理。个人 MCP（目标以 `user:` 开头）、空间、会话、资源下载及跨环境操作的控制请求经当前就绪的 `capabilities` 流转发给 Server；本地句柄不外传，断线不重放。所属执行结束、取消或超时，句柄即作废，重启后不恢复。撤权或停用能力也会限制本机调用。
- **业务授权**：Server 以实际执行用户和空间校验转发请求。运行 Shell 或开启 YOLO 不会扩大权限。例如垃圾箱操作要求空间 Owner；永久删除还要求明确的用户确认，不能用 Shell 审批代替。操作者不能用执行期命令为自己发起的工具调用补审批。
- **MCP 与资源**：宿主 MCP 根据启用列表和工具过滤规则装配 stdio/HTTP 服务。个人 MCP 的文件类型参数经受管传输直传对象存储并改写为资源引用，大文件与媒体结果校验后原子发布到冻结工作目录下的 Temp，不向执行调用方返回签名 URL。Builtin 的 Direct Tool 由 Server 按当前个人插件工具绑定执行，不经宿主 MCP 或 Execution IPC。

## 宿主能力引擎

### 本机语言服务器

Builtin 与 Local 在执行中使用同一 Daemon 的语言服务器目录及共享池。先用 `kk-cli lsp list` 查看可用状态；需要安装时按目录中的服务 ID 请求该主机受支持的平台包。获准使用环境的执行可以安装，只有环境所有者可以卸载受管包；在用时拒绝卸载，可等查询结束后再试。查询失败先核对文件后缀、运行时依赖和实际宿主路径，不回退到 Studio RPC。

语言服务器按本机目录中声明的文件后缀匹配，多项匹配时取声明顺序最靠前的一项。Daemon 从文件所在目录向上查找项目根，不越过最近的 `.git` 所在目录：优先取最高层的 `rootMarkers` 匹配目录，其次取离文件最近的 `firstMatchMarkers` 匹配目录，均未命中则使用文件所在目录。Bash 基础配置更新后，新查询使用新一代池，旧池在已有查询结束后关闭。`read` 的 LSP 标识只表示文件匹配可用服务，不表示查询已成功。

### 文件、进程与临时资源

- **文件、检索、LSP 与 Agent 上下文**：写入与编辑在落盘前先只读计算完整 diff 预览。检索由 Go 原生实现并遵循 `.gitignore`：搜索根只接受目录或普通文件，目录中的特殊文件跳过并计入 `Not searched`，以不阻塞且不跟随链接的方式打开并复核句柄，防止 FIFO 或符号链接调包导致阻塞或越界；`.gitignore` 不跟随符号链接，`info/exclude` 跟随。多行 `grep` 归一 CRLF 后按行去重，取消立即失败且不返回部分结果，规则见[文件检索参数与完整性](spec.md#文件检索参数与完整性)。命令和语言服务器运行使用 Daemon 采样的非交互登录 Bash 环境；仅把自定义语言服务放进项目 PATH 不会让它加入本机受管目录。Agent 上下文只读取本轮选中的技能。开启项目技能时还会读工作目录下的 `.agents/skills/`，项目技能优先。用户全局规则与项目规则独立读取。
- **本机 Runtime**：卡片连接提供探测入口，不保证原生软件已安装。探测和启动共用当前登录 PATH；同账号下的不同卡片可能共享原生配置和插件。安装探测不打开模型会话。查询原生目录可能加载扩展或访问已配置的服务，不能视为无副作用的探测。
- **跨平台原生进程监管**：Linux 采用独立 session 配合 subreaper 收养，Windows 采用 Job Object，macOS 对开启后代跟踪的命令由辅助进程周期采样登记后代，终止时核对进程身份并回收已观察到的后代。未开启周期采样时，辅助进程在收到所有者关闭通知时也会检查仍可观察的子进程。Windows 没有温和停止信号，`Terminate` 立即强杀 Job 并由后台共享清理独立完成（不随调用方超时取消，后续调用汇入同一清理）；`Wait` 因调用方取消中断时不记为收敛失败，仍可重试。限额与门闩顺序见[原生进程限额](spec.md#运行时与能力引擎限额)。
- **受管在线更新**：先检查受保护调用和 IDE 是否空闲，再暂停进程准入并清理受管进程。准备交接不代表升级成功；交接失败且原 Daemon 仍在运行时恢复进程准入。外层瞬时更新任务失败只写按 `operationId` 命名的 `.update-job-<operationId>.json`，`last-operation.json` 留给持锁官方安装器发布，监视时官方同 ID 终态优先于外层失败诊断，见[在线更新](spec.md#在线更新)。
- **受管 Temp 配额与墓碑**：索引清单保存在卡片私有目录，正文存放在工作区受管临时目录（自动写入忽略全部文件的 `.gitignore`）。`shell`、`find`、`grep` 超出内联预算的大文本直接流式写入 Temp 并返回有界预览，`tool.maxOutputMib` 是返回结果的硬限额，不是命令产生原始输出的限额；内联预览和 Temp 捕获另有固定限额，不提供软预算设置。Temp 超出配额时按过期优先再按最早发布回收，活跃租约与执行持有受保护不被回收；删除操作留存墓碑防止重放。容量与回收周期见[受管 Temp 配额](spec.md#运行时与能力引擎限额)。
- **Local Agent**：Local Agent 为每次本地运行启动独立监管的 Node 桥接进程，通过原子持久化的本地账本与 Server 断线对账并裁剪过长输出。桥接进程分别限制前台晋升元数据、近期终态和总任务身份数，终态去重不保存完整正文历史。已知终态和已淘汰终态的非重开更新忽略；被淘汰身份在显式重开或前台转后台时重新接纳（不恢复旧标题元数据），身份满额时优先回收最老的淘汰标记而不是中断会话。结束会话时先结清暂存预览，再按存活顺序定稿剩余任务后发送 `ended`，限额与顺序见[桥接任务缓存限额](spec.md#运行时与能力引擎限额)。

## 受管 IDE 与宿主文件

Server 验证视图绑定与环境访问权限，Daemon 代理到本机 code-server，并通过本机管理接口处理视图生命周期。IDE 无法打开时，先检查环境是否协商出 `ide`、Server 和 Daemon 的受管构建是否匹配，以及浏览器的 IDE Origin。视图失权或重绑时，原绑定不能继续发起宿主请求。

支持共享文档的受管内核通过管理连接的 `kkStudioDocuments` 通道访问[宿主存储与管理接口](spec.md#受管-ide-的共享文档宿主接口)。code-server 从连接取得视图和绑定代次，不接受编辑器自行指定。Daemon 按环境与规范文件路径保存唯一草稿，视图关闭只结束订阅。编辑器收到其他工作台的改动后更新本地副本；提交版本落后时只合并有共同基准、互不冲突的修改。磁盘文件身份或原始字节改变时拒绝覆盖。

普通文件 API、Git、Shell、Agent 和本机 LSP 读取磁盘文件，不消费 IDE 共享草稿。保存前的检查不能代替操作系统的跨进程写入锁；不协作的外部进程仍可能在检查与替换之间改写文件。

## 本地运行细节

### 本地运行的监管时限

Daemon 的启动等待为 60 秒，只持续到首个 `session`；启动请求的连接时限为 65 秒，不是进程的执行时限。授权的新启动窗口为 5 分钟，时钟偏差允许 10 秒。单次控制请求由调用方 context 限时，不限制已接受运行的寿命。

`agent-turn` 流从提交 OPEN 到收到 OPEN_ACK 的握手限时 10 秒，超时只重置该流。已建立的流在运行中没有输出空闲超时，也没有总执行时限；等待两小时以上不会触发 Daemon 自动停止。收到唯一终止帧 `ended`，或桥接进程关闭 stdin 不再接收命令时，Daemon 开始 20 秒退出等待；本地回合调用进程监管终止时传入 15 秒的调用方超时和 1 秒宽限参数：POSIX 进程树先按 1 秒宽限温和停止再强杀，Windows 忽略宽限立即终止 Job（该次等待超时不影响已启动的后台清理）。桥接进程另有业务时限：仅等待后台任务时，连续两小时没有原生事件会结束等待；待审批期间清除计时器，最后一项审批结束后若仍在等待则重新计满两小时。

日志保留窗口为 24 小时，存活运行不参与过期清理；按已有授权对账时，已持久化的记录优先于授权年龄判断。事件体的短时背压只影响记录交付，不是进程空闲时限。

### Local Agent 帧与控制

控制协议版本为 2，`local-agent` 能力版本为 8。`run_id` 是本地运行的业务编号，`execution_id` 标识执行代次；`control_id` 标识允许追加、停止和审批的控制目标，可以跨多个模型回合保持不变，不是原生进程 ID 或回合的开始条目。请求 UUID、流代次 UUID 以及原生会话、任务、问题和审批标识不当作业务编号解析。

bridge 输出帧支持 `session`、`text`、`thinking`、`tool`、`step`、`job`、`input`、`waiting`、`resumed`、`compaction`、`question`、`approval`、`approval_closed`、`subagent`、`subagent_item`、`subagent_dropped` 和 `ended`。其中 `subagent_dropped` 由 Daemon 产生：未确认正文超过预算一半时，它替换新的 `subagent_item`，为主对话留出空间。`session` 必须是第一帧且不能重复；原生程序未能打开会话时没有 `session`，首帧直接是结果为失败或中止的 `ended`（启动失败的错误码为 `session_open_failed`）；Daemon 无法启动桥接进程时自行上报同样格式的首帧，错误码为 `launch_failed`；两种启动失败的原因写在 `ended` 帧的 `outcome.message` 中，桥接 stderr 被丢弃；同一流的 epoch 固定，序号从 1 连续递增。控制请求的应答帧 `result{id,outcome}` 不带 epoch 与 seq。未知类型被拒绝。Daemon 验证帧封装后将完整 JSON 写入日志并交付订阅者，不重建业务字段；但 `ended` 帧的 `outcome` 不可解析或 `kind` 为空时，Daemon 记录警告，改用 `code` 为 `local_protocol_error` 的失败 `ended` 帧同时写入终止事实与事件流。

`ended` 是唯一终止帧。Daemon 自身的启动或监管失败也用 `ended` 和 `outcome{kind: "failed", code, message}` 表示。终止事实与退出证据分别保留。

追加输入的 `steer` 将控制请求的 `request_id` 原样传为 bridge 的 `requestId`。停止单个后台任务使用 `stop_job{jobId}`，任务 ID 非空且不超过 256 字节；只有原生会话报告 `stopJob` 能力时才发送，否则返回 `UNSUPPORTED_CAPABILITY`。审批决定要求会话报告 `approve` 能力。Daemon 将控制协议的 `approvalId` 放入 bridge 命令 `approve{requestId, decision, reason}` 的 `requestId`。审批 ID 非空且不超过 256 字节，原因不超过 4 KiB。审批不登记控制回执，重复发送已关闭的请求不会再次执行决定。只有 `answer` 和 `steer` 可以在断线后用原请求 ID 只查回执。校验和重试限制见[本地运行控制](spec.md#本地运行控制)。

启动计划的用户输入不包含平台提醒或历史交接。平台提醒及交接文件引用单独放在 `freshSessionPrefix`，由 bridge 仅在新建原生会话时拼接；恢复成功的会话不消费此前缀。运行时探测的 `permissionMode` 可以为空，不把未知权限方式推断成任何默认模式。

### 本地日志持久化与背压

本地运行使用独立的元数据及追加事件段，持久化成本不随离线积压增长。事件和元数据都落盘后才交付；离线只等待一次宽限，随后裁剪正文而不结束执行。终止、退出与控制事实独立保留；恢复如实报告事件缺失。文件布局、提交顺序与崩溃恢复规则见 [本地日志存储规范](spec.md#本地日志持久化与背压)。

#### 持久化基准

每帧追加事件并同步落盘，再同步发布元数据；每帧成本不随事件积压量增长。可用 `TMPDIR=/真实磁盘上的临时目录 go test ./internal/localagent -run '^$' -bench '^BenchmarkJournalSave$' -benchtime=100000x -timeout 30m` 测量目标存储。基准使用 `b.TempDir()`，未指定 TMPDIR 时可能落在 tmpfs，不能据此推断物理磁盘的持久化延迟。写入量统计为应用层字节，不包括文件系统块、日志及重命名开销。

持续 `ACK` 与全程离线各 3,072 帧（`3 * bodyBudget / 1024`）的监管测试分别验证交付、裁剪及终止事实。

## 参考文档

- [Daemon 规格契约](spec.md)：Daemon 卡片目录权限、双重锁、运行时限额及验收入口
- [kk-cli 命令参考](kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考
- [连接与能力架构](../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商
- [Harness Environment](../server/harness/environment.md)：Environment 原子能力目录、JSON Schema 唯一源与协议硬限额
- [内置工具与异步委派](../server/harness/builtin-tools.md)：Builtin Agent 内置工具的权限、窗口分页、审批预览与失败输出格式

---

上级：[Environment](README.md) · [系统设计](../system-design.md)
