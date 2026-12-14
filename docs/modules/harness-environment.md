# Harness Environment

`harness-environment` 定义 Agent 使用主机能力的内核契约：路由身份、原子能力目录与调用侧发送语义。[Platform](platform.md) 的 `platform-daemon-server` 拥有 Gateway 与 Daemon 的 wire 协议及按连接代际、路由租约与 `invocationId` 裁决调用的 [`EnvironmentDaemonServer`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServer.java)。修改调用参数或协议时，以对应模块的值对象、schema 与 codec 为准；主机进程侧的实现见 [Environment Daemon](daemon.md)，数据库、WebSocket 与对象存储由 Platform 与 [Web](web.md) 经窄端口接入。

## Environment 身份

[`EnvironmentId`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/EnvironmentId.java) 是规范 UUID 路由身份：构造与解析只接受 `UUID#toString()` 的小写 canonical 文本，空白、大小写变体与其它形状一律拒绝，`toString()` 也只输出该形式。

Environment 资源、绑定卡片与 Harness Work 亲和性共用这个 UUID。产品展示名与历史名称的冻结由 [Platform](platform.md)维护；调用目录在具体 capability arguments 中显式给出。Studio 保存的完整卡片配置（`daemonConfig`）属于产品侧持久状态，不进入 wire；本机卡片只保存绑定身份、Studio 公钥与凭据，Daemon 通过已认证控制连接读取 Studio 当前配置。卡片备注 `note` 只在 Studio 展示与提示词中使用，不由 Daemon 回报或消费。

## 原子能力目录

[`EnvironmentCapabilityCatalog`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalog.java)
定义了全部原子能力。
[`EnvironmentCapabilityDescriptor`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityDescriptor.java)
只有三个契约属性：

```text
id / inputSchema / defaultTimeout
```

目录按固定 canonical 顺序排列，共 13 项：

| capabilityId | 默认超时 | `workdir` | 模型映射 |
| --- | --- | --- | --- |
| `fs.read` | 1 分钟 | 无 | `read` |
| `fs.write` | 1 分钟 | 无 | `write` |
| `fs.edit` | 1 分钟 | 无 | `edit` |
| `fs.edit.preview` | 1 分钟 | 无 | 内部只读审查 |
| `fs.write.preview` | 1 分钟 | 无 | 内部只读审查 |
| `process.exec` | 5 分钟 | 必填 | `shell` |
| `fs.grep` | 15 秒 | 无 | `grep` |
| `fs.find-files` | 15 秒 | 无 | `find` |
| `lsp.goto-definition` | 3 分钟 | 无 | `lsp_goto_definition` |
| `lsp.workspace-symbols` | 3 分钟 | 无 | `lsp_workspace_symbols` |
| `lsp.java-decompile` | 3 分钟 | 无 | `lsp_java_decompile` |
| `agent.context` | 15 秒 | 无 | 内部上下文读取 |
| `host.directories` | 15 秒 | 无 | 宿主目录选择器 |

`fs.edit.preview`、`fs.write.preview`、`agent.context` 与 `host.directories` 只由内部调用，不映射为模型工具；其余 9 项由 Contributor 映射为模型工具。
[`EnvironmentCapabilityIds`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityIds.java)
固化标识；Contributor 的 visibility 决定模型选择面。

capability 身份是 [`EnvironmentCapabilityId`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityId.java)
的 canonical 形式：`[a-z0-9]+(?:[.-][a-z0-9]+)*`，最长 128 字符。

各能力的 arguments schema 是冻结的 classpath 资源。模型可见的 `shell` 工具在调用时使用回合冻结的 cwd 作为默认目录；调用者可显式指定目录。无论来源如何，映射到 `process.exec` 的参数都必须包含目标 Daemon 文件系统上的绝对
`workdir`；`fs.read`、`fs.write`、`fs.write.preview`、`fs.edit`、`fs.edit.preview`、`fs.grep` 与 `fs.find-files` 的 `path`
在 Daemon 执行时只接受目标主机上的绝对路径，相对路径直接拒绝，且不接受 `workdir`。Harness 的 `read` 工具会先拦截 `resource://` URI 并交给平台读取器，只有本地绝对路径才发送给 `fs.read`；其他文件工具也只接受 Environment 绝对路径。三个 `lsp.*` 能力的本地 `path`
必须是绝对路径，相对路径直接拒绝，也不接受 `workdir`。反编译 `target` 接受绝对 class 路径、`file:` 或 `jdt:` URI。
`process.exec` 的 `workdir` 必须是目标 Daemon 文件系统上的绝对现存目录。模型未显式指定目录时，由 shell 工具从冻结的 cwd 提供该值；不会从 Daemon 进程 cwd、HOME 或 Environment 根推断。

能力描述符只描述底层执行契约，独立于 Prompt 提示词、界面渲染、可见性与副作用标记；模型可见的工具层映射由 Contributor 侧完成，Daemon 依据能力标识查找本地实现。未知能力在执行前失败；连接握手校验控制协议版本。`find` 只有在 Studio 和 Environment Daemon 都支持 `fs.find-files` 时才能执行；升级时应同时更新两端。

内部目录补全 `host.directories` 只返回当前目录、上级、根目录和直接子目录的名称。省略 `path` 时从 Daemon 用户的 home 开始；每页最多 64 个名称，下一页传回该页的 `path`，并用最后一个名称作 `after`。纯空白、含控制字符或非 UTF-8 的名称不作为候选，也不占用分页名额。不读取文件正文，不作为 Agent 工具。目录补全仅在 Studio 与 Environment Daemon 均协商支持 `host.directories` 时可用；在线但未提供该能力的 Daemon 不能用于目录补全，客户端不会改读浏览器本机目录。Chat Space 入口在宿主往返前后复核当前账号使用该环境的权限。

`agent.context` 通过通用能力通道调用。调用方必须发送 `builtinAgentsMdPaths` 数组、绝对 `cwd` 和 `skillNames`（最多 128 个非空白名称）；Studio 对缺省配置填入 `["~/.agents/AGENTS.md"]`，配置为 `[]` 时不读取全局规则。规则文件按 `builtinAgentsMdPaths` 顺序返回，再附加 `<cwd>/AGENTS.md`；参数拒绝原始重复条目，Daemon 展开并清理路径后再按规范路径去重，缺失文件跳过。每个规则文件最多 32 KiB，规则读取失败、无效或超限时整个调用返回错误，不返回部分上下文。空技能选择只读规则。成功时 `detailsJson` 包含三个数组：
`skills`（按请求顺序返回 `{name, description, path}`）、`rules`（按全局列表、项目顺序返回 `{path, content}`）、
`missingSkillNames`（按请求顺序列出找不到的名称，不视为失败）。无效或无法读取的技能条目被省略，原因记入 Daemon 诊断日志。路径均为规范化的宿主绝对路径。
[输出 Schema](../../harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas/agent.context.output.json)
描述 `detailsJson`；Daemon 的查找规则和限制见 [Agent 上下文](daemon.md#agent-上下文)。

## 执行与传输契约

[`EnvironmentCapabilityCatalog`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalog.java) 是原子能力描述符与输入 schema 的唯一事实源，[`daemon/internal/capability/schemas`](../../daemon/internal/capability/schemas) 是同一批 schema 的生成副本。能力在 Daemon 本机执行（[`daemon/internal/coding`](../../daemon/internal/coding/) 与 [`daemon/internal/lsp`](../../daemon/internal/lsp/)），Java 侧只保留调用方契约：
[`EnvironmentCapabilityExecutionRequest`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityExecutionRequest.java) 组合 descriptor、call（标识与 arguments）、timeout、可选 `ExpectedFile`（仅 `fs.edit` / `fs.write`）与可选 `imageInputTier`（`720P`、`1080P` 或 `ORIGINAL`）。Harness 工具调用携带关联 `TURN_START` 冻结的图片档位；其它直接调用未提供档位时使用发送时的当前系统档位，但 `fs.read` 必须显式提供档位。非法档位在请求构造时拒绝，不会默认或静默回退。`workdir` 只属于具体工具的 arguments（仅 `process.exec`）。带执行授权的 `process.exec` 同时在 `ExecutionIdentity.cwd` 携带回合冻结的会话目录，供 `kk-cli` 结果物化；显式覆盖 `workdir` 只改变进程启动目录。timeout 是上游解析后的有效值，执行层原样采用，0 表示无限 execution deadline。

[`EnvironmentCapabilityTransport`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityTransport.java) 是调用方的传输窄端口：

```java
EnvironmentCapabilityExecutionHandle invoke(
    EnvironmentId environmentId,
    EnvironmentCapabilityExecutionRequest request,
    EnvironmentCapabilityExecutionListener listener);

EnvironmentCapabilityExecutionHandle attach(
    EnvironmentId environmentId,
    UUID invocationId,
    EnvironmentCapabilityExecutionListener listener);
```

传输外壳只携带冻结的 `environmentId`，不携带第二份 workdir。`attach` 用于接管已经在其他节点或原执行中发出的远端调用：它要求当前连接处于 READY 且本节点持有有效 READY 租约，未处于 READY、租约无效或节点处于排空中直接抛 [`EnvironmentCapabilityUnavailableException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityUnavailableException.java)；它为指定的 `invocationId` 登记在途记录并立即下发 `RECOVER` 而不发送 `INVOKE`；同一 `invocationId` 已处于活跃在途状态时抛 `IllegalArgumentException`，若存在历史 tombstone（如本节点此前放弃等待该调用）则允许替换 tombstone 并重新登记在途记录。事件契约与 `invoke` 一致：`PROGRESS* -> exactly one terminal`，`RECOVER_NOT_FOUND` 以 [`EnvironmentCapabilitySendUncertainException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilitySendUncertainException.java) 结束。发送阶段的异常具有固定语义：

| 异常 | 语义 |
| --- | --- |
| [`EnvironmentCapabilityBusyException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityBusyException.java) | 明确未被远端受理，调用方可安全重试 |
| [`EnvironmentCapabilityUnavailableException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityUnavailableException.java) | 服务不可用，调用确定未执行 |
| [`EnvironmentCapabilitySendUncertainException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilitySendUncertainException.java) | 请求可能已被远端接收且可能已产生副作用，调用方必须停止自动重放 |

拿到执行句柄后，事件严格遵循 `PROGRESS* -> exactly one terminal`：远端 `FAILED` 与 `CANCELLED` 分别转换为 [`EnvironmentCapabilityFailedException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityFailedException.java) 与 [`EnvironmentCapabilityCancelledException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCancelledException.java) 交给监听器。终态产生后到达的事件一律丢弃，取消指令直接透传给底层句柄。服务端在并发入站帧、接管与回收竞态下如何维持该顺序，见 [回调顺序与背压上界](#回调顺序与背压上界)。

[`EnvironmentCapabilityExecutionHandle`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityExecutionHandle.java) 是执行收尾的窄契约：

```java
void cancel();
boolean isCancelled();
void terminate(EnvironmentCapabilityTerminationCause cause);
Duration terminalDeliveryGrace();
```

`cancel()` 请求取消，`isCancelled()` 表示已收到停止请求，不证明远端执行已经结束。
`request.timeout` 是 capability 的远端执行预算，`0` 显式表示无界；
`terminalDeliveryGrace` 是终态传输恢复窗，不控制 Daemon 的执行计时器。
生产远端句柄在 invoke 时冻结当前 `heartbeatTimeout` 为该窗口，因此它只覆盖终态回传与重连恢复，
不是额外执行时间，也不会重置执行预算。Platform Tool Gateway 从发送前起只合成一次等待上界
`request.timeout + terminalDeliveryGrace`；partial 和重连不延长它，`timeout` 为 `0` 时保持无界，
不得因恢复窗变成有界等待。恢复窗内到达的真实终态（包括执行预算耗尽后的输出）原样保留。
缺少终态到期时返回 UNKNOWN，外部效果不确定，不可自动重放；到期或等待线程中断时调用
`terminate(cause)`，原子移除 server 在途记录、登记 tombstone、请求远端取消并释放 transfer，
迟到事件丢弃且后续重连不再恢复为执行；本地放弃不证明远端副作用已停止或回滚。null 或负的 `terminalDeliveryGrace` 是句柄契约违规：Gateway 显式失败并终止
未收敛的在途执行，不按 `ZERO` 静默兜底；等待上界换算异常同样先释放资源，再把原始异常向上抛出。
普通 `cancel()` 仍保留等待远端终态的协作语义。
Daemon Runtime 的唯一 invoke timer 通过 `context.signal` 区分 `TIMED_OUT` 与 `CANCELLED`；
执行器完成清理后交付真实结果，Runtime 不提前抢占终态，见 [Daemon 的超时与取消收尾](daemon.md#能力装配与运行时调度)。

能力结果 [`EnvironmentCapabilityResult`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityResult.java) 是 `callId` 加 `contents`（至多 64 项）、`error` 与 `detailsJson`（至多 1 MiB UTF-8 的 JSON 对象）。`contents` 承载工具结果，`error` 表示失败，能力特有的结构化细节放在 `detailsJson`。

## daemon wire 协议会话与消息流

Daemon 在 `/ws/daemon?environmentId=<UUID>` 上建立 Mux WebSocket；查询参数只提供只读路由提示，不承载认证信息。Noise IK 使用卡片固定的 Studio 公钥。握手后的首个受保护 Mux `AUTH` 携带 `REGISTER(environmentId: UUID, daemonInstanceId: UUID, token, protocolVersion: 7)`，Studio 接受注册后以 `AUTH_ACK` 返回新生成的 `routeGeneration` UUID。Daemon 先打开唯一的 `control` 流，Studio 收到 READY 后在同一条 Mux 连接上打开 `capabilities` 流。两条流的 Envelope 共用 Protobuf 入口 [`control.proto`](../../platform/daemon-server/src/main/protocol/control.proto)，传输层由 [`ControlProtocolCodec`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java) 进行四字节大端长度前缀成帧与 protobuf 解析/领域映射，[`ControlProtocolValidator`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolValidator.java) 施加单阶段应用层语义校验。消息集合包括：

```text
control:
  SETTINGS / ENVIRONMENT_CONFIG / READY / HEARTBEAT / RUNTIME_STATUS
  UPDATE / UPDATE_RESULT / ERROR / P2P_SIGNAL / GRANT_UPDATE / GRANT_ACK
capabilities:
  CAPABILITY_CONFIG / CAPABILITY_CONFIG_RESULT
  INVOKE / STARTED / PROGRESS / COMPLETED / FAILED / CANCEL / CANCELLED
  RECOVER / RECOVER_NOT_FOUND / EXECUTION_EXITED / EXECUTION_EXIT_ACK
  EXECUTION_CALL / EXECUTION_RESULT / ENV_OPERATION_RECEIPT_QUERY / ENV_OPERATION_RECEIPT_RESULT
  RESOURCE_UPLOAD_REQUEST / RESOURCE_UPLOAD_TICKET / RESOURCE_UPLOAD_COMMIT
  TEMP_PUBLICATION / TEMP_PUBLICATION_RESULT
  IDE_COMMAND / IDE_RESULT / LOCAL_TURN_CONTROL / LOCAL_TURN_RESULT
```

Protobuf `Envelope` 的固定字段为：

```text
message_type / environment_id / invocation_id? / payload (oneof body)
```

`ENV_OPERATION_RECEIPT_QUERY` / `ENV_OPERATION_RECEIPT_RESULT` 在冻结的证据宿主 Daemon 实例 READY 连接的 `capabilities` 流上交换。查询用 `requestId` 关联一次请求，包含至多 32 个 `{kind, operationId, sourceExecutionId, turnId}`；结果按原序逐键回显该实例保存的退出或发布状态。COPY 的 `CopyOutcome.NOT_STARTED = 8` 沿用此现有查询/结果交换，不新增 Envelope；它表示该已认证操作未进入发布流程，且不允许同一 operation 重放发布。该交换不携带发起端授权，也不启动、续租或重放业务操作。证据宿主路由因 Environment 归档关闭后不能重新注册；若原实例不可达，查询不能制造回执，Studio 保持待确认或允许显式放弃，而不保证所有操作都能取得确认。

`environment_id` 是规范小写 UUID 字符串作用域。调用与资源上传消息通过非空 `invocation_id`（UUID 字符串）关联具体执行；IDE 命令与回执同样携带请求 UUID；而 `SETTINGS`、`READY`、`HEARTBEAT`、`RUNTIME_STATUS`、`UPDATE`、`UPDATE_RESULT`、`P2P_SIGNAL`、`GRANT_UPDATE`、`GRANT_ACK` 与 `ENVIRONMENT_CONFIG` 作用于整个连接作用域，不携带 `invocation_id`。

重连恢复按 `invocationId` 以不终止执行的 `RECOVER` 取回在途调用（Daemon 回放 STARTED，或重放冻结的终态与退出确认），只有调用方已表达取消意图的调用才重放 `CANCEL`；各调用沿自己的 STARTED/PROGRESS/终态推进。

握手与调用时序：

```text
Studio -> SETTINGS
Studio -> ENVIRONMENT_CONFIG
Daemon -> READY(daemon_version, host_info, runtime_status)
Daemon -> HEARTBEAT(runtime_status)*
Daemon -> RUNTIME_STATUS(runtime_status)

Studio -> OPEN(capabilities), Catalog / Select / Applied
Studio -> INVOKE(max_output_bytes, image_input_tier)
Daemon -> STARTED
Daemon -> PROGRESS*
Daemon -> RESOURCE_UPLOAD_REQUEST
Studio -> RESOURCE_UPLOAD_TICKET(PENDING | READY | FAILED)
Daemon -> RESOURCE_UPLOAD_COMMIT
Studio -> RESOURCE_UPLOAD_TICKET(READY | FAILED)
Daemon -> COMPLETED | FAILED
Daemon -> EXECUTION_EXITED

Studio -> CANCEL
Daemon -> CANCELLED | 已冻结的终态重放
Daemon -> EXECUTION_EXITED | 已保存的退出确认重放

Studio -> RECOVER（同实例重连后取回，不终止执行）
Daemon -> STARTED(replayed=true) | 已冻结的终态重放
Daemon -> EXECUTION_EXITED | 已保存的退出确认重放

Studio -> IDE_COMMAND
Daemon -> IDE_RESULT

# control
Studio -> GRANT_UPDATE(sequence, grants, revoked)
Daemon -> GRANT_ACK(sequence)
```

空的 `SETTINGS` 握手绑定连接的 Environment。Daemon Temp 使用固定策略：每张 Environment 2 GiB、发布后保留 72 小时、每 30 分钟清理。

每个 `INVOKE` 携带 `max_output_bytes` 与必填 `image_input_tier`：输出上限按发送时的当前系统工具输出设置（MiB）换算为字节；Harness 工具调用对所有 capability 使用其 `TURN_START` 冻结档位（Builtin 在冻结模型调用时读取系统设置 `storageMedia.imageTier`），确保一次回合内不受后续设置变化影响。非 Harness 直接调用使用当前系统档位；其中 `fs.read` 调用方必须显式提供该档位，缺失时在发送前拒绝。档位只能是 `P720`、`P1080` 或 `ORIGINAL`，任何无效字符串均拒绝。Daemon 使用该次调用携带的值：`fs.read` 读图片时按该档位缩放，`max_output_bytes` 限制缩放后字节；`ORIGINAL` 按原件字节检查。图片另有 32 MiB 输入字节和 4000 万像素的上限；非图片不受图片档位影响。平台在每个 `RESOURCE_UPLOAD_REQUEST` 到达时按当前设置复核上传声明大小；超限会返回该调用的 `FAILED` 上传票据与统一工具输出超限错误，不会断开连接。

Studio origin 由绑定卡片指定。Daemon 管理就绪后，Studio 在同一 Mux 连接打开 `capabilities` 协商启用集合。宿主工具调用及回执、`IDE_COMMAND`、`IDE_RESULT` 走该流；授权更新走 `control`。能力配置见[连接与能力设计 §6.2](../connection-refactor.md#62-路由调用与配置)。

`daemon_instance_id` 是 Daemon 进程构造期随机生成一次、所有重连复用的规范 UUID；Studio 在同实例重连后，对未收敛调用发送 `RECOVER`（已取消的发送 `CANCEL`）而绝不重发 `INVOKE`，Daemon 命中 journal 时重放既有事实，副作用不重复执行。不同实例接管将旧调用判为结果不确定。两端在途记录均为进程内状态，协议不保证跨 Backend 重启的执行恢复。Noise 握手失败直接关闭承载；受保护注册校验失败返回 `GOAWAY(UNAUTHORIZED)`。

## 载荷与编解码

控制协议各帧的载荷均为 Protobuf 强类型消息，集中定义于 `control.proto`。传输层由 `ControlProtocolCodec.readFrame` 从 Mux 流按长度前缀读取并解析 protobuf，再调用 `ControlProtocolValidator` 施加一次性的应用层语义校验；服务端核心 `DaemonSession.receive` 假定输入帧已通过 wire 校验，只执行会话语义与状态机校验（如 `READY` 仅允许一次、环境标识匹配等）。出站方向由 `ControlProtocolCodec.encodeFrame` 经 `ControlFraming` 成帧。

宿主环境元数据持久化：[`DaemonReadyMetadataCodec`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/DaemonReadyMetadataCodec.java) 编解码 `daemonVersion + hostInfo`，由 Server 持久化到 `ready_metadata`。运行状态快照只保存在连接会话内存中，不持久化；MCP、LSP 与 Local Agent 各自的配置问题随当前 READY 连接持久化，断开后不作为当前连接状态返回。`environment_connection` 保留：
- `ready_metadata`：最后接受的 READY 宿主 metadata，断线保留。实际 Daemon 版本只取此上报事实。
- `recent_events`：最近 200 条去敏、有界运维事件，包括更新失败；不作为锁或完整审计账本。

`READY` 携带宿主侧的环境元数据与当前运行状态。环境元数据（`HostInfo`）只包含目标操作系统、CPU 架构、时区、Daemon 进程用户、用户 HOME 与操作系统临时目录，不包含卡片备注或可编辑配置。时区是 IANA 区域名（如 `Asia/Shanghai`）或 UTC 偏移（`UTC`、`UTC+08:00`、`UTC-03:30` 这类 `UTC±HH:MM`，偏移不超过 18 小时）：Unix 上取自 `TZ` 或 `/etc/localtime` 指向的区域名，取不到时退回当前偏移；Windows 只上报当前偏移。运行状态（`RuntimeStatus`）由 revision 与状态详情组成：

```text
runtimeStatus: {
  revision: int64 (正整数)
  status: {
    daemonVersion: string
    update: {
      targetVersion: string
      downloadedBytes: int64 (非负)
      totalBytes: int64 | null (非负且不小于已下载量)
    } | null
    configuration: {
      appliedVersion: int64 | null
      proxyUrl: string | null
      error: { version: int64, code: string, field: string | null } | null
    }
  }
}
```

运行状态（含 foundation 配置的已应用版本、代理值与规则错误）通过 `RUNTIME_STATUS` 或心跳载荷同步；无更新时 `update` 为 null。Server 仅在接受更高 revision 后替换会话快照；同 revision 内容不同是协议错误，更低 revision 视为迟到快照忽略。能力配置错误另按能力名、版本、错误码与字段记录，并在当前 READY 租约下持久化；MCP、LSP 与 Local Agent 各使用自己的配置 proto 与应用结果，不能与 foundation `ENVIRONMENT_CONFIG` 的版本/错误混为一项。

`IDE_COMMAND` 与 `IDE_RESULT` 是连接上的 IDE 控制通道。`GRANT_UPDATE` / `GRANT_ACK` 按序更新并确认连接及流授权；IDE 的 `ide-data` stream grant 绑定视图引用与 binding epoch。资源上传控制消息（`RESOURCE_UPLOAD_REQUEST`、`RESOURCE_UPLOAD_TICKET`、`RESOURCE_UPLOAD_COMMIT`）通过 `invocationId` 与 `transferId` 精确关联单次传输。二进制字节不进入控制通道，实际 PUT 上传由 Daemon 直连对象存储。

### 宿主准备查询

建会话、Fork、Builtin 回合的规则与 Skills、Local 发送及手动压缩的运行时探测，都由当前 READY Environment 的 owner 执行。定时运行使用同一路径。入口与 owner 不同则在认证的节点 Mux 上经 NodeRpc 单跳查询；限目录判定、目录列表、`agent.context` 和 Local 运行时查询，不转发任意能力调用。目录判定只验证目标目录，补全则通过 `host.directories` 分页读取直接子目录。查询不改写会话的逻辑 cwd。

宿主准备证据绑定 Environment 与 Daemon 进程实例；同一实例重连可沿用已经读到的证据，不要求 owner 或传输代次保持不变。新的 Daemon 实例不能代答旧实例的请求。Local 只有收到匹配的合法探测结果才能判定运行时未安装或不支持，探测失败不是否定证据。

### IDE 数据流与多节点路由

IDE 网关通过优先级 1 的 `ide-http` 流将页面与宿主资源请求送至当前 Daemon。`IdeStreamOpen` 包含 `view_id`、`binding_epoch`、`method`、`path_and_query`、`headers` 与可选 `content_length`；只有网关校验通过的页面请求可附带 `studio_origin` 和 `static_base`。`OPEN_ACK` 只确认 Mux 流已打开，不代表上游 HTTP 响应；应用回传包含实际 status 和 headers 的响应元数据，再发送原始 HTTP body，并以 FIN 表示方向结束。双向流关闭或连接结束时释放相应 IDE 请求资源。

浏览器不要求粘性路由；非 owner 节点收到 IDE 流量时，从 `environment_connection` 和 `cluster_node` 找到 owner 节点，在认证的节点 Mux 上开一条 `ide-http` 流转发给 owner。owner 变化或内部转发失败时终结请求，不改投另一节点重放副作用。预签名资源 PUT 由 Daemon 直接请求对象存储，不进入 Mux IDE 流。Environment 归档时关闭活动 Daemon 连接。

`transferId` 是同一 invocation 内一次资源传输的稳定关联键。控制面只承载元数据：单条控制消息至多 16 MiB 字节，FAILED 与 ERROR 说明至多 4096 字符。[`DaemonPresignedPut`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/DaemonPresignedPut.java) 限制方法只能是 `PUT`、URL 至多 4096 字符、header 至多 16 条且名与值各至多 1024 个 UTF-8 字节（与 Daemon 的字节口径一致，非 ASCII 头部不会单方面被拒）；预签名票据的 `expiresAtEpochMs` 是正整数 epoch 毫秒，由 `ControlProtocolValidator` 校验，协议中不存在 `Instant` 文本。协议验证未知字段、必填字段、canonical UUID、摘要与 ticket 状态；嵌入的 JSON 文本严格校验重复键和尾随内容。

工作台的数据连接使用端到端 `ide-data` 流，浏览器与 Daemon 之间可走 P2P 或中继。它不经过 `ide-http`，也不属于 `INVOKE` 工具调用。详见 [IDE](ide.md)。

## workdir 词法契约（`process.exec`）

[`DaemonWorkdirSyntax`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/DaemonWorkdirSyntax.java) 的 `requireAbsolute(workdir, operatingSystem)` 是发送前的纯文本校验：

- 拒绝 null、空白、周边空白、ISO 控制字符与超过 `MAX_LENGTH = 2048` 的值；
- 拒绝 `~/`、`~\` 以及未展开的 `$VAR`、`${VAR}`、`%VAR%` 占位符，不做 home 或环境变量展开；
- Unix（Linux/macOS/WSL）目标要求 `/` 开头的绝对路径；
- Windows 目标接受 drive-rooted（`C:\dir`、`C:/dir`）或 UNC（`\\server\share`、`//server/share`）路径，拒绝 drive-relative 与 root-relative 形式，并把分隔符归一为 `/`。

该校验只判定词法形状，不使用 Backend 本机 `Path` 解析远端路径。目录是否真实存在、是否为目录、是否可访问，由 Daemon 以自己的文件系统判定。

## 依赖边界

生产依赖为 [Common](common.md)（见 [`pom.xml`](../../harness/environment/pom.xml)）；Runtime 与 Platform 等 Java 模块单向依赖能力契约，Daemon 通过协议及生成的能力 schema 消费契约。连接服务的依赖见 [`platform/daemon-server/pom.xml`](../../platform/daemon-server/pom.xml)，方向由仓库检查 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 校验。

## 服务端会话核心

`platform-daemon-server` 服务端核心管理连接代际、路由租约围栏与按 `invocationId` 关联的在途调用。它不持久化任何状态：数据库、WebSocket 和对象存储由宿主通过 lease、channel 与 ticket 端口接入，可用内存 fake 在普通单元测试中驱动；进程重启后的会话事实由 Daemon 重新握手建立。

### 会话建立与租约围栏

`EnvironmentDaemonServer` 实现核心服务接口：面向会话管理的 [`DaemonSessions`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonSessions.java) 与面向产品调用方的 `EnvironmentCapabilityTransport`。此外它提供 `isReady`、`holdsReadyLease` 与 `expire(handle)` 供宿主判定与收敛，并为 [IDE](ide.md) 提供 `requestIde` / `abandonIde` 通道与连接代际快照 `connectionIdentity`。

一次连接的建立顺序固定如下：

```text
WebSocket /ws/daemon?environmentId=<UUID>
  -> 只读当前路由代次
  Noise IK -> protected Mux AUTH(REGISTER(environmentId, daemonInstanceId, token, protocolVersion=7))
  核心 -> leaseStore.tryAcquire                          # 校验 token、当前代次和租约并原子登记
Studio -> AUTH_ACK(routeGeneration)
Daemon -> OPEN(control) -> DaemonSession
  核心 -> SETTINGS                                  # 空载荷，绑定连接的 Environment
  核心 -> ENVIRONMENT_CONFIG(当前 foundation 配置：proxy_url / bash_executable)
Daemon -> READY(daemonVersion, hostInfo, runtimeStatus)    # 应用成功后才发送
  -> leaseStore.markReady                                # 围栏失效即协议错误
Studio -> OPEN(capabilities), Catalog / Select / Applied
Studio -> CAPABILITY_CONFIG(capability, version, payload)* # 已启用能力的配置
Studio -> RECOVER（已取消的调用发送 CANCEL），不重发 INVOKE
Daemon -> CAPABILITY_CONFIG_RESULT(capability, version, code?, field?)*
Daemon -> HEARTBEAT(runtimeStatus)*
  -> leaseStore.heartbeat                                # 围栏失效即协议错误
close(connectionId)
  -> leaseStore.release                                  # 围栏下释放租约
```

负责 foundation 配置下发的会话端口按 `environmentId` 读取窄端口 `EnvironmentConfigSource`（`find(EnvironmentId)
-> Optional<EnvironmentConfigSnapshot(version, config, capabilityConfigs)>`），不接触 runtime Repository 或 DTO。foundation `ENVIRONMENT_CONFIG` 只传完整的 `bash_executable` 与 `proxy_url` 快照；Daemon 的本地配置缓存也只保存这份 foundation proto。缓存不可读或校验失败时记录去敏警告并忽略，以初始配置继续启动。初始控制流、READY 后核对、`environment_changed` 通知与心跳对账都读取数据库当前版本；只有数据库版本高于本连接已发送版本时才发送完整快照，发送成功入队后推进 `lastSentVersion`。来源查询失败保留当前会话与待对账意图，由下一次心跳或通知重试；通知按 UUID 单飞合并，查询在会话锁外执行。MCP、LSP 与 Local Agent 使用各自的 capability proto，经能力流分别发送，使用相同的环境配置版本；应用结果按能力跟踪，只有配置问题随当前 READY 连接持久化。

[`DaemonLeaseStore`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonLeaseStore.java) 表达围栏返回值，[`LeaseBindResult`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/LeaseBindResult.java) 以 `Acquired`、`Rejected`、`RetryLater` 三态表达认证与抢占结论；`markReady`、`heartbeat` 与 `holdsReadyLease` 以布尔值表达围栏是否仍然成立。心跳只续租；心跳或独立 `RUNTIME_STATUS` 携带更高 revision 时，核心先替换会话快照；仅状态内容实际变化时，再通过 `runtimeStatusChanged` 在有效 READY 租约围栏下发布失效提示。重复、旧快照及仅 revision 变化不发布。发布异常或围栏失守时核心关闭连接，不尝试自行修复路由。

注册失败（包括旧代次、未过期租约和已归档卡片）返回受保护的 `GOAWAY(UNAUTHORIZED)`；存储异常直接关闭承载。未经确认的候选连接不会改写在线路由。

### 调用所有权与并发

调用按 `(environmentId, invocationId)` 关联。同一 Environment 的多个 invocation 并发持有；传输队列负责有界出站，工具执行 admission 由调用层管理。`invoke` 按固定顺序复验：

1. 校验 capability descriptor 与 [`EnvironmentCapabilityCatalog`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalog.java) 完全一致，并要求 `call.id` 是 canonical UUID；
2. 读取本节点 READY 连接与其 `leaseToken`，没有 READY 连接即判定环境不可用；
3. 能力 input schema 要求 `workdir` 时（当前仅 `process.exec`），按该连接 READY 时冻结的目标 OS 做词法校验；
4. 在核心锁外调用 `leaseStore.holdsReadyLease` 复核归属，存储不可用同样判定环境不可用；
5. 在连接状态锁内二次复核 READY 与围栏代次，登记 `ActiveInvocation` 并递交 INVOKE，把 [`DaemonOfferResult`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonOfferResult.java) 的三态映射为调用结果。

| 递交结果 | 映射 | 确定性 |
| --- | --- | --- |
| `ACCEPTED` | 返回执行句柄 | 帧已交给本地出站队列；不等于对端已收到 |
| `BUSY` | [`EnvironmentCapabilityBusyException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityBusyException.java) | 帧确定未发送，连接保持可用，调用方可安全重试 |
| `CLOSED` | [`EnvironmentCapabilityUnavailableException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityUnavailableException.java) | 帧确定未发送，调用确定未执行 |

同一 Environment 内重复使用相同活动 `invocationId` 属于调用方错误，在发送任何帧之前即被拒绝。传输递交时抛错会关闭连接，但返回活动句柄，等待同实例恢复；不能把这条路径解释为确定未执行。恢复时，旧连接代际或初次递交结果不确定的在途调用发送相同 `invocationId` 的 `RECOVER`，仅已有取消意图时发送 `CANCEL`，绝不重发 `INVOKE`；当前代际刚成功初次递交 INVOKE 且尚未取消的调用保持排除。这些判断集中在连接状态锁内，避免 READY 与新调用并发时误恢复。Daemon 命中 journal 时，`RECOVER` 回放 STARTED 或既有终态与独立退出事实，不停止仍在运行的 scope；`CANCEL` 才要求停止。未命中时 Daemon 发送 `RECOVER_NOT_FOUND`，服务端将在途调用收敛为结果不确定的 [`EnvironmentCapabilitySendUncertainException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilitySendUncertainException.java) 并释放已绑定上传。取消意图与成功递交代际分别记录，BUSY/CLOSED 不算送达，也不靠空转轮询重试。

### 资源上传控制面

每个 `ActiveInvocation` 至多维护 `MAX_TRANSFERS_PER_INVOCATION = 16` 个以 `transferId` 唯一标识的 `TransferBinding`，上限的存在意义是阻止失控 Daemon 无界创建上传行。控制流程：

```text
RESOURCE_UPLOAD_REQUEST
  -> invocation 必须仍活动且属于当前 READY Environment
  -> 严格解码元数据，并在任何存储副作用前按请求到达时的当前工具输出上限校验声明大小
  -> 超限时为该 transfer 返回带统一错误文案的 FAILED 票据，不作为协议违规断开连接
  -> 其余请求首次在核心锁外调用 ticketService.reserve，把结果固化为该 transfer 的票据事实

RESOURCE_UPLOAD_COMMIT
  -> transfer 必须已申请，uploadId 必须等于服务端签发值
  -> 在核心锁外调用 ticketService.commit

COMPLETED
  -> 结果引用的每个 uploadId 必须属于本 invocation、已 READY、只引用一次
  -> mediaType / name / size / sha256 必须与 REQUEST 完全一致
  -> 保留结果实际引用的上传给 history 物化事务，释放其余上传
```

同一 `transferId` 的重复同形 REQUEST 是幂等的：有效票据直接复用；PENDING 的 PUT 签名到期后，只能在原预约内为同一 `uploadId`、对象键与校验条件换签。预约已超时、已消费或进入清理则拒绝换签，不创建新行或延长预约 TTL。同一 transfer 漂移为不同请求、对未申请的 transfer 提交、使用与签发值不同的 uploadId、引用已释放的 transfer，都是协议违规。[`DaemonResourceTicketService`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonResourceTicketService.java) 的所有数据库与对象存储动作、票据回调与释放动作都在核心状态锁之外执行；同一 binding 自身串行化重复 reserve/commit，因此同实例重连重放不会重复创建上传行。

票据服务异常统一转换为固定的 `resource upload is unavailable` 失败回执：预签名 URL、签名 header 与存储异常原文都不进入控制面反馈。`FAILED` 票据不缓存，允许在 invocation deadline 内再次触达服务；`FAILED`/`CANCELLED`、接管、`expire` 与调用放弃都幂等释放全部未消费上传，而 `COMPLETED` 只释放未被结果引用的上传。

Daemon 跳过已到期的签名，并在调用预算内有限次重取票据；未到期的 401/403 不重放，可恢复的存储 5xx 只有限次重试。PUT 返回 412 表示条件写没有覆盖已有对象，不表示传输成功：Daemon 必须提交同一绑定，由 Studio 核验后返回 READY 才能引用资源。网络清理结果不明时不自动重发。

二进制字节不经过会话核心：核心只处理有界元数据与票据，并在任何外部 I/O 之前完成作用域、预算与绑定校验。

### 受管更新与准入

`EnvironmentDaemonServer` 额外承载专用管理通道（`UPDATE` / `UPDATE_RESULT`），它不经过 capability 目录，因此即使连接未注册任何普通 capability，连接仍可完成认证并承载版本查询与受管更新。

- `beginUpdate(environmentId, operationId)`：要求当前节点 READY、无在途调用、无其它活动 operation；成功后登记该 operation，此后该
  Environment 的普通调用在起点 busy。同一 operationId 重复准入幂等。
- `sendUpdate(environmentId, command)`：只在同一 operation 已准入时下发 `UPDATE`；命令未进入传输时按 BUSY/UNAVAILABLE 收敛。
- `endUpdate(environmentId, operationId)`：只有与当前登记一致的 operationId 才释放准入，旧 operation 不能释放新 operation。
- `UPDATE_RESULT` 只做协议校验后转交 `EnvironmentUpdateListener` 在核心锁外消费；核心不判定最终成功。

「一个 Environment 同一时刻至多一次更新」由核心内存准入保证：`UPDATE` / `UPDATE_RESULT` 不落任务表，Server 只保留各 Environment 当前 operationId 的内存准入标记，不保存命令正文或更新历史，也不提供历史查询。更新期间对旧二进制的
任何替换都由独立 OS 作业调用官方安装器完成，核心只负责准入、下发与回执转发。

### 终态唯一与迟到帧

`COMPLETED`/`FAILED`/`CANCELLED` 回调、实例接管与显式 `expire` 竞争时只有一个赢家；已终结 invocation 的标识由 `MAX_INVOCATION_TOMBSTONES = 1024` 的有界 tombstone 记录，超限时优先淘汰退出确认已交付的最旧条目，只有全部条目都仍在等待退出确认时才淘汰最旧条目。

- `expire(handle)` 由调用方在自身 deadline 上判定超时：它至多发送一次 `CANCEL`，不向 listener 补发终态，并把该 invocation 移出活动恢复集合，之后到达的 daemon 终态被 tombstone 静默丢弃。同一有界 tombstone 保留原 listener 与发起调用时的 daemon 身份：随后真正到来的 `EXECUTION_EXITED` 仍调用 `onExitConfirmed()` 一次；其它 daemon 身份与重复帧都不确认。条目被容量淘汰后不再保留 listener 或 daemon 身份，迟到确认不再交付；该帧与未知 invocation 一样被安全忽略并记录 DEBUG 日志，连接保持打开，关闭本身不是退出证据。退出确认与结果终态无关，取消、超时和断连本身不产生它。若终态或 `expire` 已移除活动调用而退出确认尚未交付，同一 daemon 实例重新 READY 时只为该 tombstone 重发一次 `CANCEL`，让 Daemon 从 journal 重放既有终态/退出事实或停止仍运行的执行范围；绝不重发 `INVOKE`，不重新执行。未知 `CANCEL` 不产生确认，已交付或已被淘汰的条目、以及不同 daemon 身份都不触发重发。
- `onExitConfirmed()` 的回调交付不等于退出账本已提交。回调失败只记录固定阶段与异常类名，不记录原始异常正文或凭据，也不阻断后续回调；重复 ACK 不重试失败写入，不补造持久退出事实。
- 物理连接失效**不**终结在途调用：同一 `daemonInstanceId` 重连 READY 后，旧代际或初次递交结果不确定的调用以相同 `invocationId` 发送 `RECOVER`，绝不重发 `INVOKE`；Daemon 命中 journal 时回放 STARTED 并继续执行，或重放既有终态/退出事实；只有调用方已表达取消意图的调用才重放 `CANCEL` 并停止 scope。控制连接的一次抖动因此不会停止仍在运行的命令，调用仍由原 listener 收敛。
- 身份不同的新 Daemon 接管 Environment 时，旧在途调用恰好一次地以 [`EnvironmentCapabilitySendUncertainException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilitySendUncertainException.java) 收敛为结果不确定，并释放其上传；新进程从自己的实例事实开始接受调用。旧主机副作用的停止或回滚仍需独立核查。
- 已终结 invocation 的迟到或重放 `COMPLETED`/`FAILED`/`CANCELLED` 由 tombstone 吸收并静默丢弃，`STARTED`/`PROGRESS` 同样不回调；完全未知的调用帧（既不在活跃在途表也不在 tombstone 中）安全忽略并记录 DEBUG 日志，连接保持打开，Daemon 的 journal 随后在 `RECOVER` 中重放事实。
- `STARTED` 的可选 replayed 字段仅允许 true，表示已有 journal 记录的重放。

资源上传控制帧与终态的先后顺序由两端共同保证：Daemon 只在「调用仍活动」与「发送」的临界区内出站控制帧，核心则在终态核对前拒绝一切未就绪、伪造、重复或与申请不符的上传引用。

#### 优雅排空与路由释放

会话关闭或 Environment 归档时，服务端关闭活动 Daemon 连接并释放对应路由租约；连接终止会收敛其控制会话和活动 IDE 流。

[`EnvironmentDaemonServer`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServer.java) 的 `drain()` 编排节点退出：对当前全部活动会话调用 `control.drain()`（Mux `GOAWAY` 后刷新并关闭 control 流），并以各自的 `leaseToken` 调用 [`DaemonLeaseStore.release(...)`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonLeaseStore.java) 主动释放路由租约，供新节点接管；排空开始后，准入请求返回 `RetryLater`，`attach` 判定环境不可用；`invoke` 校验会话状态与 READY 租约。排空期间调用方放弃在途执行时（`expire`）只做本地退场与释放 transfer，不向 Daemon 发送 `CANCEL` 帧，远端调用留给下一个 owner 重新挂接。

#### 回调顺序与背压上界

`DaemonSession.receive` 不要求调用方串行化同一连接的多帧。核心的保证是：状态推进在 `gate` 内按到达顺序完成，回调批次在该顺序下入队，再由单一 drainer 在锁外同步执行，因此并发 `receive` 不会让同一连接上的 `PARTIAL*` 越过其后的 terminal。批次的执行不走任何异步 executor，drain 就发生在投递该帧的调用线程上：回调耗时直接构成该调用方的背压，而不是转嫁给另一个线程池形成无界积压。

等待执行的批次以每连接固定上界 `DaemonCallbackQueue.MAX_PENDING_BATCHES = 64` 约束（入站排队本身由传输适配器拥有，核心不感知其容量）。达到上界即 fail-closed：丢弃该帧、关闭连接，并把该 Environment 仍在途的调用一次性回收为 [`EnvironmentCapabilitySendUncertainException`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilitySendUncertainException.java)，与实例接管同语义（回收回调追加在同一队列尾部，因此不会迟到于已入队的 partial）。

跨连接代际的精确边界：被接管或回收的 invocation 不再活动，因此旧连接队列里**尚未开始**的 partial 会在 drain 时复核活动性并静默丢弃，不会在新连接的 terminal 之后投递；已经进入 listener 的 partial 回调不做撤销承诺。

### 锁边界

理解并发时先区分协议推进、状态快照与回调执行。连接级 monitor 为 `DaemonConnectionSession.gate`、同一会话的
`stateLock` 与核心 `EnvironmentDaemonServer.inventory`；调用与 transfer 另有各自 monitor：

| monitor | 保护对象 |
| --- | --- |
| 每个连接代际的 `gate` | 该连接的入站协议处理序列与该连接待执行回调批次的排队 |
| 同一会话的 `stateLock` | 该连接的协议字段（绑定、`leaseToken`、`ready`、清理标记、目标 OS） |
| 核心 `inventory` | 环境目录、连接目录、`invocationId` 目录与 tombstone |
| 每个 `ActiveInvocation` | 其 transfer 集合与取消意图（终态标记是无锁 `AtomicBoolean`） |
| 每个 `TransferBinding` | 该 transfer 的请求事实、已签发 uploadId、票据缓存与释放标记 |

协议推进在 `gate` 内可以进入 `stateLock`（例如 READY、心跳与入站帧处理）；`inventory` 只作为叶子使用，持有它时不回调会话。
租约存储访问发生在 `gate` 内时不持有 `inventory`、`ActiveInvocation` 或 `TransferBinding`。`invoke` 在 `stateLock` 内完成
围栏复核与在途登记，票据服务 I/O、上传释放、连接清理以及全部 listener/session 回调都在这些 monitor 之外执行，因此回调中重入核心 API 不会死锁。

回调本身不占用 `gate`：一帧产生的回调批次只在 `gate` 内按处理顺序入队，之后由单一 drainer 在锁外同步执行，其余并发 `receive` 把批次留在队列里即返回。因此同一连接上不存在两个线程同时执行回调，`onPartial` 阻塞只会推迟该连接后续批次的 drain，不会阻塞其他连接的协议处理，也允许回调内重入 `receive`。核心不持久化任何状态：进程重启后的会话事实由 daemon 重新握手建立。

### 注入端口与宿主设置

宿主提供租约存储、权威配置、会话及更新通知、资源上传、退出回执与配置对账执行器。

[`EnvironmentServerSettings`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentServerSettings.java)
携带心跳超时（同时用作租约期限）与资源字节上限，以 supplier 注入并在每个判定点现读，因此宿主修改配置立即
生效，核心不缓存配置。[`EnvironmentSessionListener`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentSessionListener.java)
在每次 READY 后于锁外唤醒宿主；生产组合 listener 依次唤醒 Harness Work dispatcher、异步
远端退出对账，失败彼此隔离，也不回滚已经成立的 READY 会话。另一个 Daemon 实例在本节点接管某个 Environment 时，
连接服务关闭该 Environment 的旧会话，使旧连接上的全部活动 IDE Mux 流失败；绑定旧代际的 IDE ticket 与 cookie 在下一次使用时由
[`IdeGenerationState`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeGenerationState.java) 判定为 `REPLACED` 并返回 409。同一实例断线重连不触发该接管路径。
生产组合 listener 的 READY、心跳与宿主动作独立隔离失败；失败时以 WARN 记录 Environment ID、
动作名与异常类型，不输出异常正文。租约断开与释放的数据库写入失败按未成功处理，同时记录操作与 Environment ID。

持久化实现（连接注册、租约、上传行与对象存储）与 WebSocket 传输实现在 `platform-runtime` 与 `web` 模块完成适配；`platform-daemon-server` 只定义窄端口语义，不感知 SQL、bucket、对象 key 或 Spring。

## 包架构

| 包路径 | 职责与边界 |
| --- | --- |
| `fun.fengwk.kkstudio.harness.environment` | canonical Environment UUID，无 I/O |
| `fun.fengwk.kkstudio.harness.environment.capability` | 固定目录、schema、执行与传输 SPI、发送确定性与终态契约 |

连接服务包架构见 [Platform](platform.md#daemon-连接服务)。

## 源码与测试

主要源码入口：[`EnvironmentId.java`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/EnvironmentId.java)、[`EnvironmentCapabilityCatalog.java`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalog.java)、[`EnvironmentCapabilityTransport.java`](../../harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityTransport.java)、[`ControlProtocolCodec.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodec.java)、[`ControlProtocolValidator.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolValidator.java)、[`DaemonSessions.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonSessions.java)、[`DaemonSession.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonSession.java)、[`EnvironmentDaemonServer.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServer.java)、[`DaemonConnectionSession.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonConnectionSession.java)、[`EnvironmentConfigSource.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentConfigSource.java)、[`DaemonReadyMetadataCodec.java`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/DaemonReadyMetadataCodec.java)。

测试守卫：

- [`EnvironmentIdTest.java`](../../harness/environment/src/test/java/fun/fengwk/kkstudio/harness/environment/EnvironmentIdTest.java) 与 [`EnvironmentCapabilityIdTest.java`](../../harness/environment/src/test/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityIdTest.java)：身份与 capability id 的 canonical 解析与拒绝规则。
- [`EnvironmentCapabilityCatalogTest.java`](../../harness/environment/src/test/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalogTest.java)：13 项能力的固定顺序、workdir schema 边界与模型/内部能力映射。
- [`EnvironmentCapabilityContractTest.java`](../../harness/environment/src/test/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityContractTest.java) 与 [`EnvironmentCapabilityTransportTest.java`](../../harness/environment/src/test/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityTransportTest.java)：请求归一化与 timeout 原样传递、结果体积边界、发送异常分类、事件顺序与终态唯一。
- [`ControlProtocolCodecTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/protocol/ControlProtocolCodecTest.java)：成帧大端长度、超限防爆（16 MiB 上限）、强类型 Protobuf 消息往返与各消息类型字段校验。
- [`DaemonReadyMetadataCodecTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/DaemonReadyMetadataCodecTest.java)：宿主 metadata 只接受 `{daemonVersion, hostInfo}` wire 形状，未知字段、缺失字段与非法值都被拒绝。
- [`DaemonWorkdirSyntaxTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/DaemonWorkdirSyntaxTest.java)：workdir 占位符、长度、跨 OS 与分隔符归一规则。
- [`EnvironmentDaemonServerTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServerTest.java)：以内存 fake 验证握手/租约围栏、并发调用、终态与 expire 竞争、同实例恢复/异实例接管、上传幂等/绑定校验/清理，以及回调保序、重入和积压超限失败关闭；[`EnvironmentDaemonServerIdeTest.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServerIdeTest.java) 覆盖 IDE 通道的准入、单次回执与断线收尾。基座 [`EnvironmentDaemonServerTestSupport.java`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServerTestSupport.java) 只表达核心依赖的窄端口语义。
- [`DaemonWebSocketEndpointTest`](../../web/src/test/java/fun/fengwk/kkstudio/web/daemon/DaemonWebSocketEndpointTest.java) 覆盖 WebSocket 准入；[`MuxIdeCrossLanguageTest`](../../platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/transport/MuxIdeCrossLanguageTest.java) 使用真实 Java ↔ Go Noise Mux 检查控制帧定界、IDE 视图 epoch 拒绝、HTTP Range 响应、WebSocket 升级结果与半关闭。后者使用测试身份，不覆盖生产 WebSocket 准入或 Daemon 注册。

覆盖率门禁为各模块 POM 中绑定到 `verify` 的 JaCoCo `check`：能力目录由 `harness-environment` 按类检查；控制编解码器、`EnvironmentDaemonServer` / `DaemonConnectionSession` / `DaemonInvocationTracker` / `DaemonTransferCoordinator` / `DaemonIdeCoordinator` / `DaemonUpdateCoordinator` 由 `platform-daemon-server` 按类检查，传输实现按包检查，行覆盖率均不低于 `0.90`。

---

上级：[系统设计](../system-design.md)。相关文档：[Common](common.md)、[Harness Runtime](harness-runtime.md)、[IDE](ide.md)、[Environment Daemon](daemon.md)、[Platform](platform.md)。
