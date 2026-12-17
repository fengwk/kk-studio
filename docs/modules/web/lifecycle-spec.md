# 启动装配与停机排空规格

本篇定义 Web 层装配单元边界、插件缓存参数、优雅停机顺序与时间预算，以及本模块验证入口。

## 装配职责与缓存参数

| 装配域 | 职责与运行参数 |
| --- | --- |
| **插件目录与实例缓存** | 冻结启动期插件与画布函数目录；按 `(ownerUserId, pluginId)` 有界缓存实例，默认 `max-entries = 128`、`idle-timeout = PT5M`，每 **1 分钟**回收空闲实例；监听 `plugin_changed` 仅唤醒凭据刷新 |
| **执行内核与驱动装配** | 装配 Builtin / Local 双驱动、持久化与锁、内置工具目录、插件资源网关、执行处理器、租约心跳、退出确认日志、本地优先实时总线与 Daemon 会话监听（异实例接管时令旧 IDE 代次返回 409 `REPLACED`） |
| **产品调度与监听** | 装配 Canvas 函数调度器、ChatSpace 定时排期调度器、双通道 PostgreSQL LISTEN 与事件分发保护；订阅 `system_settings_changed` 回读快照并同步本节点 Daemon 服务端 |

## 优雅停机排空契约

- **生命周期相位**：执行排空生命周期的 Spring `SmartLifecycle` 相位设为 `Integer.MAX_VALUE`（数值越大越先执行停止），确保先完成本地与远端排空，再由集群生命周期注销节点租约。
- **开关与幂等**：`workersEnabled = false` 时仍先完成启动期执行日志恢复，保持控制与查询接口可用。重复 `start` / `stop` 幂等且加锁串行。`dispatcher.start()` 失败时回滚分发器并复位运行态，`dispatcher.stop()` 抛错时保留运行态允许重试。
- **统一总截止预算**：总预算为 `drainTimeout + leaseDuration`（默认 **`60s + 30s = 90s`**），下层组件共享同一单调截止时刻，不再各自开启新租约窗口：
  1. 停止任务分发器继续认领新任务；
  2. 以 `drainTimeout` 等待本地物理执行自然完成；
  3. 在剩余总预算内通过隔离虚拟线程并行执行 Daemon 排空（停发 `CANCEL`、发 `GOAWAY`、释放租约）与可重挂远端工具移交。超时或中断时不将其视为物理退出或远端 ACK。
  4. 以剩余总预算等待被取消的本地执行体结束并持久化退出证明，再关闭物理执行生命周期；仍无法证明时保留执行日志锁直至 JVM 退出。

## 验证与测试入口

- **Web 集成测试**：[`web/src/test`](../../../web/src/test/java/fun/fengwk/kkstudio/web) 在真实 PostgreSQL 上覆盖数据库迁移、32 MiB 严格 JSON 上限与 413 映射、控制器边界、事件流与静态缓存策略。
- **真实端到端验收**：真实 Daemon 与 code-server 端到端集成验收见 [`IdeProductionChainAcceptanceTest`](../../../web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java)。

---

上级：[启动装配与停机排空](lifecycle.md) · [Web](README.md) · [系统设计](../../system-design.md)
