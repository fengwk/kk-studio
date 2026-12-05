# Local Agent 回合协议

Local Agent 的宿主是 Environment 上的 Daemon。Studio 接纳的是 Catalog 快照及用户输入；原生 CLI 配置（`runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`）与工作目录来自已接纳的回合，不从后来编辑的 Catalog 读回。`launchArgs` 是参数列表，不是 shell 命令。每张 Environment 的 `daemonConfig.localAgent.maxConcurrentSessions` 下发为 Daemon 的并发上限；未设置时使用 Daemon 默认值 4。

## 对账与结算

`LOCAL_TURN` Work 以稳定 `turnId` 为键，绑定 Environment，只有该环境当前 READY 路由的 owner 节点可领取。一次 Work 租约是写入围栏，不是重新启动的授权。Worker 以原执行授权和已提交的 journal cursor 发出 ATTACH；只有无接受记录、无已知历史并且原宿主和路由仍完全匹配的 `NOT_STARTED` 响应才允许发送 START。对账发现 epoch 不匹配时不能接续旧流。对提问的回答使用原 `turnId`、问题 ID 与稳定请求 ID。

Agent-turn 流的 ACK 表示 Studio 已提交这一事件对应的 Entry、状态和 cursor；ATTACH 和 OPEN 都不代表 ACK。`turn_ended` 是逻辑终态，不能据此确认进程退出。`LOCAL_TURN` 退出账本以 Daemon 受管执行代次为身份，只有独立的正向退出回执才可确认已启动代次退出。Studio Worker 停止或移交不会提供退出证据。

## 实现位置

[`harness/agent-local`](../../harness/agent-local) 提供 `LocalAgentDriver` 的冻结计划和 `LocalTurnWorker` 的协议驱动。`PostgresqlLocalTurnStorage` 通过 Driver 私有视图接入 Harness 事务。本模块不单独注册 Web Driver；当前可直接验证的是协议与事务边界。Daemon 端的安全模型、打包路径和调试入口见 [Daemon](daemon.md)。

上级：[System](../system-design.md)。
