# Local Agent 回合协议

Local Agent 的宿主是 Environment 上的 Daemon。Studio 接纳的是 Catalog 快照及用户输入；原生 CLI 配置（`runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`）与工作目录来自已接纳的回合，不从后来编辑的 Catalog 读回。`launchArgs` 是参数列表，不是 shell 命令。每张 Environment 的 `daemonConfig.localAgent.maxConcurrentSessions` 下发为 Daemon 的并发上限，允许 1–128；未设置时使用 Daemon 默认值 4。

## 对账与结算

`LOCAL_TURN` Work 以稳定 `turnId` 为键，绑定 Environment，只有该环境当前 READY 路由的 owner 节点可领取。一次 Work 租约是写入围栏，不是重新启动的授权。Worker 以原执行授权和已提交的 journal cursor 发出 ATTACH；只有无接受记录、无已知历史并且原宿主和路由仍完全匹配的 `NOT_STARTED` 响应才允许发送 START。对账发现 epoch 不匹配时不能接续旧流。对提问的回答使用原 `turnId`、问题 ID 与稳定请求 ID。

Agent-turn 流的 ACK 表示 Studio 已提交这一事件对应的 Entry、状态和 cursor；ATTACH 和 OPEN 都不代表 ACK。`turn_ended` 是逻辑终态，不能据此确认进程退出。`LOCAL_TURN` 退出账本以 Daemon 受管执行代次为身份，只有独立的正向退出回执才可确认已启动代次退出。Studio Worker 停止或移交不会提供退出证据。

## 运行时能力与忙时输入

HTTP 和 WebSocket 使用相同的 Thread 快照字段 `localRuntimeCapabilities`。进入回合时冻结 READY Daemon 的探测结果；`steer` 和 `answer` 还需要当前会话确认，OpenCode v2 的探测结果不能替代握手。未证实的能力为 `false`。`compact` 表示运行时支持手动压缩，不是 Studio 压缩入口的可用性；快照不会发起新探测。

忙时追加先进入持久队列。已确认支持 steer 的当前会话可按队列顺序接收文本；收到接受回执后，Studio 将输入记入当前回合并原子消费队列命令。已知未投递时保留命令，待进程退出后作为后续回合输入。丢失 RPC 回执时以同一执行和命令序号对账 Daemon journal，不重复调用原生 CLI；若最终无法确认投递，记录未知结果，不自动作为下一回合输入重送。

## 回合内宿主命令

Local 回合与 Builtin `shell` 使用同一组 `kk-cli` 执行期操作：查询空间、读取或导出会话历史、使用环境操作，以及列出或调用 MCP 和插件工具。Daemon 按冻结计划签发只绑定本次执行的句柄；Studio 按当前空间放置及 Actor 的 Environment、Agent 和委派资格授权。回合结束、停止或撤权后，旧执行不能再发起操作或续租。

跨环境 `env exec` 和 `env cp` 各以独立 `REMOTE` 子代次记账，父为发起它们的 `LOCAL_TURN`。父回合结束不替子操作确认退出；真实退出或确定未启动的回执可在父回合结束后结算。仍有待确认代次时不收割排队输入；显式放弃等待不构成退出证据。

## 实现位置

[`harness/agent-local`](../../harness/agent-local) 提供 `LocalAgentDriver` 的冻结计划和 `LocalTurnWorker` 的协议驱动，由 Web 组合根注册。`PostgresqlLocalTurnJournal` 在同一事务验证 READY 路由、锁定 Thread 和私有行，并在提交前复核 Work 租约。增量在提交游标后通过助手输出实时通道发送，并聚合到有界私有 checkpoint，供断线回读和接管后生成完整的历史消息；不逐条生成 Entry。流正文缺失时保留游标不动，逻辑终态可记录为历史缺口；独立退出回执仍按原代次结算。

挂起的原生问题对原 Actor 显示在会话待办和全局待办，按 `LOCAL_QUESTION` 区别于工具问卷。支持普通回答和拒答；要求保密的问卷只提供拒答，不把秘密写入执行 journal。也可通过 `GET /api/harness/threads/{threadId}/local-turns/{turnId}/question` 读取。对同一路径 POST 时，使用原问题的 `questionId` 与调用方生成的稳定 UUID `requestId` 提交 `answer`。读写都复核冻结 Actor 和当前授权。Stop 后不再接受回答；已派出的操作仍须对账。原 Actor 在 Stop 后显式放弃等待不等于退出，旧代次仍可接收真实退出回执。

原生历史绑定只从成功且已确认退出的回合建立；Stop 清除绑定。接纳时从本节点的 READY Daemon 读取可用的运行时版本，作为有效配置指纹的一部分。线程、Actor、Agent、Environment、cwd、runtime、有效配置指纹和接纳前的历史 head 全部相符时，Daemon 在新的受管进程中尝试恢复旧会话 ID。只在输入投递前恢复失败时才回落到新会话；一旦开始投递，不会因此重发输入。新会话收到 reminder；存在既有历史时，`<handoff_context>` 附上可共享前缀的确定性摘要与受管 Temp `history.md` 绝对路径。Studio 在启动前准备这份文件，原生恢复成功时不注入交接正文。切回 Builtin 时，只回放共享历史，原生工具记录投影为文本摘要，不作为新的工具调用。

Builtin 的 `task` 可委派冻结配置中获准的 Local 子 Agent。子执行继承 Actor、空间、Environment 和 cwd，有独立的执行 ID、原生会话和受管进程，占用宿主并发配额。Stop 和撤权沿执行树生效；确认子进程退出后，原 Join 向父工具调用交付一次结果。Daemon 端的安全模型、打包路径和调试入口见 [Daemon](daemon.md)。

上级：[System](../system-design.md)。
