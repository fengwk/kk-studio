# Local Agent 回合协议

Local Agent 的宿主是 Environment 上的 Daemon。Studio 接纳的是 Catalog 快照及用户输入；原生 CLI 配置（`runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`）与工作目录来自已接纳的回合，不从后来编辑的 Catalog 读回。`launchArgs` 是参数列表，不是 shell 命令。每张 Environment 的 `daemonConfig.localAgent.maxConcurrentSessions` 下发为 Daemon 的并发上限，允许 1–128；未设置时使用 Daemon 默认值 4。

## 对账与结算

`LOCAL_TURN` Work 以稳定 `turnId` 为键，绑定 Environment，只有该环境当前 READY 路由的 owner 节点可领取。一次 Work 租约是写入围栏，不是重新启动的授权。Worker 先以原执行授权和已提交 cursor 发 ATTACH；仅原授权、原实例和原路由匹配，且从未记录 START offer、没有接受/历史/终态/退出事实时，空的 `NOT_STARTED` 才允许第一次 START。启动授权最多发送一次：offer 已记录后不重发 prompt；对账可通过原路由 `ATTACH(seal_if_unstarted)` 取得不可启动证明。启动窗内先写入持久封存记录，日志无余量时不出具证明；启动窗结束后、保留窗内，健康日志无接受记录即可证明迟到 START 不会接纳，不再占用记录。接纳与对账共用 Daemon 的墙上时钟读数，且读数不回退。部署须将 Studio 数据库与 Daemon 的时钟偏差控制在 10 秒以内。授权的 `issuedAt` 最多可领先 Daemon 的读数 10 秒，超出时 START 以 `AUTHORIZATION_EXPIRED` 拒绝。没有同代明确证明的空查、错误或换路由结果都不证明未启动。结果区分 `DEFINITIVE_REJECTION`、`SEALED` 和 `PRE_PROCESS_FAILURE` 三种 `no_start_evidence`；不确定时保持待对账，不伪造退出。对账发现 epoch 不匹配时不能接续旧流。对提问的回答使用原 `turnId`、问题 ID 与稳定请求 ID。

Agent-turn 流的 ACK 表示 Studio 已提交这一事件对应的 Entry、状态和 cursor；ATTACH 和 OPEN 都不代表 ACK。`turn_ended` 是逻辑终态，不能据此确认进程退出。`LOCAL_TURN` 退出账本以 Daemon 受管执行代次为身份，只有独立的正向退出回执才可确认已启动代次退出。Studio Worker 停止或移交不会提供退出证据。

对账调度按是否提交了新的权威证据推进，而不是按 Daemon 是否可连接推进。已确认的同执行代次活动、且没有待对账的不确定操作时，以 500 ms 间隔正常采集事件；未知状态或尚未结算的执行在没有新证据时按 1、2、4、8、16、30 秒退避，取得新证据后恢复 500 ms。仅连接成功、重复快照、route 活跃/切换、ACK 重发、空错误字段、超时或无证明的 `NOT_STARTED` 都不是新证据；`UNKNOWN + COMPLETE` 也不是健康活动。START offer 持久化后至多发送一次，换路由只 ATTACH 同一执行；超时或无证明的空查既不代表未启动，也不代表已退出。

## 输入附件与执行持有

Local 原生输入仅包含文本和文件路径引用，不构造或自动追加原生图片输入。已接纳用户消息中的 Temp 引用必须与宿主发布回执、空间、Environment/cwd 和有效期相符；路径和文件名取自该权威回执，不接受浏览器自报路径。正式附件先验证当前 Session 的 `session_blob_ref` 持有关系与 Blob 可用性，再将字节流式发布到目标 Environment 的受管 Temp，计划只携带 Temp entry ID 和文件名。附件不可用时在输入中列为 unavailable；忙时 steer 附件同样先授权/物化，再作为路径引用。

Temp 的消费权属于消费它的 Session：Local 仅物化 `consumedBySessionId` 与当前执行 Session 完全相同的回执。Fork 会复制历史引用，但不会转移回执消费权；因此 Fork 历史里仍可见原 Temp 引用，Fork 的输入却将它列为 unavailable。源 Session 仍可继续使用自己的回执。

Daemon 对冻结的逻辑 cwd 使用统一工作区解析：将 cwd 解析为规范真实 workspace，用它校验 Temp manifest 并生成附件绝对路径；传给原生 runtime 的 cwd、会话身份和执行计划始终保持原冻结逻辑路径，不会被真实路径替换。普通附件不可用时标记 unavailable，不伪造路径。直接启动新原生会话且需要交接历史时，`history.md` 是必需输入；无法取得有效 handoff 时启动明确以 `DEFINITIVE_REJECTION` / `HANDOFF_UNAVAILABLE` 拒绝，不调用宿主，也不伪造进程退出。原生会话恢复时，handoff 是可选 fresh fallback：只有在 prompt 尚未投递且 fallback 已合法准备时才可用；缺失时不发送 fresh prompt，仍按现行原生恢复约定尝试恢复。

Daemon 对 START 实际取得的 Temp pin，以及 steer 实际取得且仍需保留的 pin 持有到受管进程范围确认退出。START 持有与接受证据同次持久化；steer 在派发前将持有与待对账回执同次持久化。确定拒绝或未投递的 steer 清除该请求持有；接受或投递结果未知时保留。逻辑终态、Abort 或断线不代表退出或释放。Temp 普通到期不会抢删执行持有的文件；确认退出或执行记录到期裁剪后释放。重启时严格读取 journal，恢复只用其中的 manifest 身份（entry ID、文件名、规范 workspace）核对 Temp manifest，不读取文件、不解析/访问用户工作区。缺失或身份不匹配的 manifest 条目会警告并逐项剔除；工作区后来移动、文件被删除但条目仍在 manifest 中，不阻止恢复，该 pin 仍可能计数并受持有保护，直到确认退出或记录到期。journal 损坏、读取/校验或持久化失败是致命错误；不会通过重发 prompt、假造退出或忽略错误来恢复。

## 运行时能力与忙时输入

HTTP 和 WebSocket 使用相同的 Thread 快照字段 `localRuntimeCapabilities`。进入回合时冻结 READY Daemon 的探测结果；`steer` 和 `answer` 还需要当前会话确认，OpenCode v2 的探测结果不能替代握手。未证实的能力为 `false`。`compact` 表示运行时支持手动压缩，不是 Studio 压缩入口的可用性；快照不会发起新探测。

Bridge 探测和打开会话使用同一 SemVer 解析及版本门槛。构建元数据不影响比较；同号预发行版低于正式版，但较高版本号的预发行版仍可超过较低正式版的能力门槛。Pi RPC 与 Antigravity 只接纳正式版；OpenCode 仅在支持的 1.x、2.x 各自版本线内比较，v2 的 steer 仍须会话握手。

忙时追加先进入持久队列。已确认支持 steer 的当前会话可按队列顺序接收文本与已授权的附件路径；收到接受回执后，Studio 将输入记入当前回合并原子消费队列命令。已知未投递时保留命令，待进程退出后作为后续回合输入。丢失 RPC 回执时以同一执行和命令序号对账 Daemon journal，不重复调用原生 CLI；若最终无法确认投递，记录未知结果，不自动作为下一回合输入重送。

Bridge 透传 OAR 的控制结果。调用 OAR 前，bridge 只在明确未投递时报告 `rejected`（`not_active` 或 `unsupported`）；`abort`、`answerQuestion` 或 `steer` 调用抛异常时报告 `kind: "unknown"`、`code: "operation_failed"`，因为命令可能已送达原生 CLI。Daemon 对 STEER、ANSWER 与 ABORT 控制结果统一分类：`accepted`、`answered`、`declined` 表示已接受；`rejected`、`unsupported` 表示确定未接受，清除题目占用及该请求的 Temp 持有；`unknown`、缺失或无法识别的 kind 一律作为 `DELIVERY_UNKNOWN`，保留题目占用和已取得的持有，拒绝同题的新 request ID。投递未知时只对账、不重发，也不触发重派。

## 手动原生压缩

空闲执行根可用 `/compact` 请求原生历史压缩。可用性查询只读：它从当前 head 的历史路径选择最近普通 Local 回合的冻结 Agent 身份与执行设置，检查当前授权、Agent 所有权/版本/driver、head、归属绑定和冻结运行时能力；不读取 Catalog 默认设置、不探测宿主，也不授予执行许可。POST 以该冻结选择重新探测，并在准备前后重新核验授权、Agent 元数据、相同历史前驱与 head；内核再做 expected-head CAS 和执行状态复核。只有 runtime 兼容且能精确恢复同一 NativeSession 时才接纳，并以冻结的 model、effort 等设置下发压缩；绑定或能力不匹配时明确拒绝，不回落到新会话。压缩不发送普通 prompt，也不生成 Studio 摘要或子 Thread。原生压缩结果结束逻辑回合，成功则记录 `NATIVE_COMPACTION` 审计条目；成功且受管进程范围确认退出后，原生会话绑定才推进到新 head，供下一普通回合继续使用。

## 回合内宿主命令

Local 回合与 Builtin `shell` 使用同一组 `kk-cli` 执行期操作：查询空间、读取或导出会话历史、使用环境操作，以及列出或调用 MCP 和插件工具。Daemon 按冻结计划签发只绑定本次执行的句柄；Studio 按当前空间放置及 Actor 的 Environment、Agent 和委派资格授权。回合结束、停止或撤权后，旧执行不能再发起操作或续租。命令入口、句柄边界及文件参数方式见 [Daemon 的 kk-cli 入口](daemon.md#kk-cli-卡片与执行期入口)。

跨环境 `env exec` 和 `env cp` 各以独立 `REMOTE` 子代次记账，父为发起它们的 `LOCAL_TURN`。父回合结束不替子操作确认退出；真实退出或确定未启动的回执可在父回合结束后结算。仍有待确认代次时不收割排队输入；显式放弃等待不构成退出证据。

## 实现位置

[`harness/agent-local`](../../harness/agent-local) 提供 `LocalAgentDriver` 的冻结计划和 `LocalTurnWorker` 的协议驱动，由 Web 组合根注册。`PostgresqlLocalTurnJournal` 在同一事务验证 READY 路由、锁定 Thread 和私有行，并在提交前复核 Work 租约。增量在提交游标后通过助手输出实时通道发送，并聚合到私有 checkpoint，供断线回读和接管后生成完整历史消息；助手文本与文本推理不因回合体量裁剪，不逐条生成 Entry。工具投影则保留每次调用的有限元数据（最多 512 次），输入预览最多 1 KiB；工具输出文本和文件变更路径预览合计最多 256 KiB，并记录图片数量/占位、其它块数量及截断状态，不保存图片 base64。该投影限额不会把正常完成回合改判为 `HISTORY_GAP`。真实流正文缺失时保留游标不动并报告历史缺口；逻辑终态和独立退出回执仍按原代次分别结算。

每个回合使用一个独立的 bridge 进程。Bridge 以 1 MiB 的 `retainedBytes` 打开 OAR 会话：旧帧的原生负载和工具负载可被裁剪，但记录、序号和文本增量仍会保留，实时投影先于裁剪。回合另有固定 16 MiB 的记录预算：按记录的 UTF-8 JSON 大小计费，不计由 OAR 单独限额的原生帧负载（工具事件仍按裁剪前大小计费），每条至少计 1 KiB。越过预算的记录仍按正常规则投影，随后 bridge 发送 `record_budget_exceeded` 逻辑错误并开始释放会话；Daemon 仍独立监督并结算受管范围的实际退出。该预算约束累计记录，不是 Node 进程的 RSS 上限。

挂起的原生问题对原 Actor 显示在会话待办和全局待办，按 `LOCAL_QUESTION` 区别于工具问卷。支持普通回答和拒答；要求保密的问卷只提供拒答，不把秘密写入执行 journal。也可通过 `GET /api/harness/threads/{threadId}/local-turns/{turnId}/question` 读取。回答 POST 使用原问题的 `questionId` 与调用方生成的稳定 UUID `requestId` 提交 `answer`，返回 HTTP 200 和类型化 `AnswerReceiptDTO {requestId, questionId, status, resultCode?}`；结果码只允许受控类别，不透传运行时任意错误文本。每个 requestId 在私有 journal 中有独立 attempt，保存规范化请求摘要、显式投递状态与可回放终态回执；相同 ID、问题和答案重放读取同一结果，不能重新调用原生运行时；同 ID 不同内容冲突。仅在原问题仍有效且上次为确定拒绝时，才允许用新 requestId 重答。最多保存 32 个准入请求。事务先复核当前 Actor 授权，再取 Thread 执行树锁，随后锁 Thread、Local turn；取树锁后重读回合与问题状态。读写都复核冻结 Actor 和当前授权。Stop 后不再接受新的回答；已派出的操作仍须对账。原 Actor 在 Stop 后显式放弃等待不等于退出，旧代次仍可接收真实退出回执。

回答请求的回执 `status` 仅为 `PENDING`、`UNKNOWN`、`ACCEPTED` 或 `REJECTED`。待办 `LOCAL_QUESTION` 投影的 `answerStatus` 则为 `UNANSWERED`、`PENDING`、`UNKNOWN` 或 `REJECTED`；有当前请求时同时携带其 requestId。`answered` / `declined` 回执结算为 `ACCEPTED` 并退出待办；明确的 `rejected` / `unsupported` 或确定的控制拒绝结算为 `REJECTED`；`DELIVERY_UNKNOWN`、`DELIVERY_PENDING` 与无法解释的结果保持 `UNKNOWN`。`PENDING` 和 `UNKNOWN` 期间卡片只读；未知结果只允许对账或沿执行根 Stop，不得新建答复请求。`REJECTED` 且原题仍有效时允许保留答案草稿并用新 requestId 重答。提问出现、attempt 状态变化、接受/拒绝、Stop 与终态关闭通过执行根定点失效通知更新会话和全局待办，不依赖全量 resync。

原生历史绑定只从成功且已确认退出的回合建立；Stop 清除绑定。接纳时从本节点的 READY Daemon 读取可用的运行时版本，作为有效配置指纹的一部分。线程、Actor、Agent、Environment、cwd、runtime、有效配置指纹和接纳前的历史 head 全部相符时，Daemon 在新的受管进程中尝试恢复旧会话 ID。只在输入投递前恢复失败时才回落到新会话；一旦开始投递，不会因此重发输入。新会话收到 reminder；存在既有历史时，`<handoff_context>` 附上可共享前缀的确定性摘要，Daemon 另附验证过的受管 Temp `history.md` 绝对路径。Studio 在启动前准备这份文件，原生恢复成功时不注入交接正文。切回 Builtin 时，只回放共享历史，原生工具记录投影为文本摘要，不作为新的工具调用。

Builtin 的 `task` 可委派冻结配置中获准的 Local 子 Agent。子执行继承 Actor、空间、Environment 和 cwd，有独立的执行 ID、原生会话和受管进程，占用宿主并发配额。Stop 和撤权沿执行树生效；确认子进程退出后，原 Join 向父工具调用交付一次结果。Daemon 端的安全模型、打包路径和调试入口见 [Daemon](daemon.md)。

上级：[System](../system-design.md)。
