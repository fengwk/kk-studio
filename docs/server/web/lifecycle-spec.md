# 启动装配与停机排空规格

停机时间从 Harness 分发器停止后开始计算。等待自然结束、移交剩余工作和确认本机退出共用一个截止时间。**等待结束不代表进程已经退出**，是否写入退出记录取决于实际证据。

## 装配职责与缓存参数

| 装配域 | 职责与运行参数 |
| --- | --- |
| **插件目录与实例缓存** | 冻结启动期插件与画布函数目录；按 `(ownerUserId, pluginId)` 有界缓存实例，默认 `max-entries = 128`、`idle-timeout = PT5M`，每 **1 分钟**回收空闲实例；监听 `plugin_changed` 仅唤醒凭据刷新 |
| **执行内核与驱动装配** | 装配 Builtin / Local 双驱动、持久化与锁、内置工具目录、插件资源网关、执行处理器、租约心跳、退出确认日志、本地优先实时总线与 Daemon 会话监听（异实例接管时令旧 IDE 代次返回空正文 HTTP 409） |
| **产品调度与监听** | 装配 Canvas 函数调度器、ChatSpace 定时排期调度器、双通道 PostgreSQL LISTEN 与事件分发保护；订阅 `system_settings_changed` 回读并更新共享快照，本节点 Daemon 服务端通过快照提供方按需读取最新设置 |

## 优雅停机排空契约

- **生命周期相位**：Spring 按相位从大到小停止，启动顺序相反。应用任务调度（画布函数、空间排期）为 `Integer.MAX_VALUE`，执行内核排空为 `Integer.MAX_VALUE - 1`，集群节点注册与数据库通知为 `Integer.MAX_VALUE - 2`。应用任务会向内核提交回合，必须先停；内核排空期间节点租约仍然有效，在线客户端仍能收到变更通知。
- **应用任务停止**：两个调度器依次停止。各自停止领取后最多等待 **10 秒**，画布调度器在等待期间每 **100 毫秒**移交一次可以移交的运行；到期仍未结束的任务被中断。这段时间不计入下表的截止时间。
- **开关与幂等**：`workersEnabled = false` 时仍先恢复执行日志，保留控制与查询接口。`start` 和 `stop` 加锁串行，重复调用幂等。
- **启停失败**：`dispatcher.start()` 失败时尝试停止分发器并复位运行态，回滚异常附在原异常上。正常停机时若 `dispatcher.stop()` 抛错，则保留运行态允许重试，尚未开始计算排空期限。

[执行生命周期](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeLifecycle.java)在停止认领后读取当前 `leaseDuration`，按单调时钟计算截止时间。总时限为 `drainTimeout + leaseDuration`，默认 **60 秒 + 30 秒 = 90 秒**。

| 顺序 | 等待上限 | 动作和结束条件 |
| --- | --- | --- |
| 等待自然结束 | `drainTimeout` | 不取消任何本机执行 |
| 移交剩余工作 | 剩余时间 | 在单条虚拟线程内依次释放模型调用的租约，停止发送 `CANCEL`、发 `GOAWAY`、释放路由租约，释放后台命令和可重新接回的远端工具的租约。执行先放弃所有权再被中断，中断不写入任务结果。超时或中断时请求中断移交线程，不等待，不能据此认定远端已确认 |
| 确认本机退出 | 剩余时间 | 等待被中断的执行结束并持久化退出证据，然后关闭执行生命周期。若仍无法证明退出，保留日志锁至 JVM 退出 |

排空期间，Daemon 服务端释放已通过准入但尚未打开控制会话的连接的路由租约并关闭其传输，拒绝这些连接打开控制会话且不发送 `SETTINGS`。

## 验证与测试入口

- **Web 生命周期与排空测试**：[`server/web/src/test/.../web/runtime`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/runtime) 覆盖执行内核装配、启动恢复与停机排空；[`server/web/src/test`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web) 覆盖数据库迁移、32 MiB 严格 JSON 上限与 413 映射、控制器边界、事件流与静态缓存策略。

---

上级：[启动装配与停机排空](lifecycle.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
