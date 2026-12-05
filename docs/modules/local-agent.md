# Local Agent 回合协议

Local Agent 的宿主是 Environment 上的 Daemon。Studio 接纳的是 Catalog 快照及用户输入；原生 CLI 配置（`runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`）与工作目录来自已接纳的回合，不从后来编辑的 Catalog 读回。`launchArgs` 是参数列表，不是 shell 命令。每张 Environment 的 `daemonConfig.localAgent.maxConcurrentSessions` 下发为 Daemon 的并发上限；未设置时使用 Daemon 默认值 4。

## 对账与结算

`LOCAL_TURN` Work 以稳定 `turnId` 为键，绑定 Environment，只有该环境当前 READY 路由的 owner 节点可领取。一次 Work 租约是写入围栏，不是重新启动的授权。Worker 以原执行授权和已提交的 journal cursor 发出 ATTACH；只有无接受记录、无已知历史并且原宿主和路由仍完全匹配的 `NOT_STARTED` 响应才允许发送 START。对账发现 epoch 不匹配时不能接续旧流。对提问的回答使用原 `turnId`、问题 ID 与稳定请求 ID。

Agent-turn 流的 ACK 表示 Studio 已提交这一事件对应的 Entry、状态和 cursor；ATTACH 和 OPEN 都不代表 ACK。`turn_ended` 是逻辑终态，不能据此确认进程退出。`LOCAL_TURN` 退出账本以 Daemon 受管执行代次为身份，只有独立的正向退出回执才可确认已启动代次退出。Studio Worker 停止或移交不会提供退出证据。

## 实现位置

[`harness/agent-local`](../../harness/agent-local) 提供 `LocalAgentDriver` 的冻结计划和 `LocalTurnWorker` 的协议驱动，由 Web 组合根注册。`PostgresqlLocalTurnJournal` 在同一事务验证 READY 路由、锁定 Thread 和私有行，并在提交前复核 Work 租约。增量在提交游标后通过助手输出实时通道发送，并聚合到有界私有 checkpoint，供断线回读和接管后生成完整的历史消息；不逐条生成 Entry。流正文缺失时保留游标不动，逻辑终态可记录为历史缺口；独立退出回执仍按原代次结算。

挂起的原生问题对原 Actor 显示在会话待办和全局待办，按 `LOCAL_QUESTION` 区别于工具问卷。支持普通回答和拒答；要求保密的问卷只提供拒答，不把秘密写入执行 journal。也可通过 `GET /api/harness/threads/{threadId}/local-turns/{turnId}/question` 读取。对同一路径 POST 时，使用原问题的 `questionId` 与调用方生成的稳定 UUID `requestId` 提交 `answer`。读写都复核冻结 Actor 和当前授权。Stop 后不再接受回答；已派出的操作仍须对账。未证实 steer 的追加由 Studio 排队，进程退出后才恢复收割。原 Actor 在 Stop 后显式放弃等待不等于退出，旧代次仍可接收真实退出回执。

原生历史绑定只从成功且已确认退出的回合建立；Stop 清除绑定。接纳时从本节点的 READY Daemon 读取可用的运行时版本，作为有效配置指纹的一部分。版本探测只证明 CLI 可用，不证明某个原生历史仍可恢复。缺少可恢复性证据时，新开会话并注入 reminder，不传旧原生会话 ID。Daemon 端的安全模型、打包路径和调试入口见 [Daemon](daemon.md)。

上级：[System](../system-design.md)。
