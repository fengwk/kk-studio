# 启动装配与停机排空规格

节点能响应查询却没有领取任务时，先查后台工作开关；停机超时时，再区分定时任务等待和内核排空。执行内核（Harness）的排空时间从分发器停止后开始计算。等待自然结束、移交剩余工作和确认本机退出共用一个截止时间。**等待结束不代表进程已经退出**，是否写入退出记录取决于实际证据。

## 装配职责与缓存参数

`prod` 不能与 `dev` 或 `e2e` 同时启用。数据库初始化后，[生产管理员初始化入口](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/ProductionAdminBootstrap.java)调用账号服务，在管理员变更加锁后判断：

- 已有启用的管理员时直接返回，不重设凭据；有账号却没有启用的管理员时启动失败。
- 没有账号时才使用 `KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME` 和 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD` 创建首个管理员。用户名未设置时默认 `kkstudio`，显式提供时必须合法。密码必填、非空白、长度 8–128 且不能使用测试密码，校验不通过则启动失败。

| 装配域 | 职责与运行参数 |
| --- | --- |
| **部署身份与取号** | 从数据库读取 `system_identity.deployment_id`；依赖数据库初始化的 `snowflakeIdGenerator` 在生产管理员初始化之前取得有效工作槽窗口。启动无可用窗口时失败；运行期无有效窗口时拒绝发号。关闭生成器停止续租和发号 |
| **插件目录与实例缓存** | 冻结启动期插件目录；按 `(ownerUserId, pluginId)` 有界缓存实例，最多缓存 **128** 个实例、空闲超时 **5 分钟**，每 **1 分钟**回收空闲实例；监听 `plugin_changed` 仅唤醒凭据刷新 |
| **执行内核与驱动装配** | 装配 Builtin / Local 双驱动、持久化与锁、内置工具目录、插件资源网关、执行处理器、租约心跳、退出确认日志、本地优先实时总线与 Daemon 会话监听（异实例接管时令旧 IDE 代次返回空正文 HTTP 409） |
| **Studio 调度与监听** | 装配 Studio 个人定时任务调度器、双通道 PostgreSQL LISTEN 与事件分发保护；订阅 `system_settings_changed` 回读并更新共享快照，本节点 Daemon 服务端通过快照提供方按需读取最新设置 |

## 优雅停机排空契约

### 谁先停止

[应用配置](../../../server/web/src/main/resources/application.yml)将 `kk-studio.harness.runtime.workers-enabled` 绑定到 `KK_STUDIO_HARNESS_RUNTIME_WORKERS_ENABLED`，默认 `true`。只有该属性为 `true` 时才注册[个人定时任务生命周期](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ChatSpaceScheduleDispatcherConfiguration.java)。[受管工作区清理](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ManagedWorkspaceCleanupConfiguration.java)使用同一开关，独立分发器并发上限为 2，按工作通知唤醒，轮询间隔为 5 秒。

- **生命周期相位**：Spring 按相位从大到小停止，启动顺序相反。个人定时任务调度为 `Integer.MAX_VALUE`，执行内核排空为 `Integer.MAX_VALUE - 1`，集群节点注册与数据库通知为 `Integer.MAX_VALUE - 2`。应用任务会向内核提交回合，必须先停；节点注册与通知服务留到内核排空后停止。
- **定时任务停止**：调度器停止领取后最多等待 **10 秒**，到期或等待被中断时，[调度生命周期](../../../server/work/src/main/java/fun/fengwk/kkstudio/work/WorkDispatcherLifecycle.java)通过 `shutdownNow()` 请求中断，不能据此认定任务已结束。这段时间不计入下表的截止时间。
- **开关与幂等**：`workersEnabled = false` 时仍先恢复执行日志，保留控制与查询接口，但不启动分发器。执行日志恢复成功后 `isRunning()` 返回 `true`，节点仍参加 Spring 停机排空。`start` 和 `stop` 加锁串行，重复调用幂等。
- **启停失败**：`dispatcher.start()` 失败时尝试停止分发器并清除 `dispatcherRunning`，不清除已完成恢复的 `started`；回滚异常附在原异常上。正常停机时若 `dispatcher.stop()` 抛错，则保留运行态允许重试，尚未开始计算排空期限。

`stop(Runnable)` 在 `finally` 调用 Spring 回调，即使已经停止或停止抛错也会调用。回调不能证明排空成功。

### 一次排空的时间预算

[执行生命周期](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeLifecycle.java)在停止认领后读取当前系统设置 `advanced.processorLeaseDurationMillis`，按单调时钟计算截止时间。总时限为 `kk-studio.harness.runtime.drain-timeout` 加处理器租约时长，默认 **60 秒 + 30 秒 = 90 秒**；分发器认领租约不计入这个预算。`KK_STUDIO_HARNESS_RUNTIME_DRAIN_TIMEOUT` 不能为负；设为零只跳过自然等待，移交和退出确认仍可使用租约时长。

| 顺序 | 等待上限 | 动作和结束条件 |
| --- | --- | --- |
| 等待自然结束 | `drainTimeout` | 不取消任何本机执行 |
| 移交剩余工作 | 剩余时间 | 在单条虚拟线程内先移交驱动工作（Builtin 模型调用、Local Agent 执行），再停止发送 `CANCEL`、发 `GOAWAY`、释放路由租约，最后释放后台命令和可重新接回的远端工具的租约。Local 移交关闭本机能力流并释放认领，不写执行结果，迟到的认领也不启动执行。执行先放弃所有权再被中断，中断不写入任务结果。超时或中断时请求中断移交线程，不等待，不能据此认定远端已确认 |
| 确认本机退出 | 剩余时间 | 等待被中断的执行结束并持久化退出证据，然后关闭执行生命周期。若仍无法证明退出，保留日志锁至 JVM 退出 |

Spring 每个停机相位的等待配置 `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` 默认 100 秒，与上述内核截止时间分开计算。调大排空或处理器租约时长时一并核对停机相位和容器退出期限。`KK_STUDIO_EXIT_CONFIRMATION_DIRECTORY` 指向每个 Server 实例独占的持久目录。

### 异常与未完成的连接

等待自然结束抛错仍会尝试移交。移交线程内任一步骤向外抛错会跳过该线程的后续步骤；工具处理器内部对单个候选项的运行时异常则记录后继续。协调线程仍尝试再次等待本机执行并关闭生命周期，复位启动标记后抛出已记录的首个异常。等待移交被中断时保留协调线程的中断标记。

[Daemon 服务端](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServer.java)先进入排空状态，等待已进入准入流程的登记操作离开临界区，再清理待接入连接，最后排空活动会话。它释放已通过准入但尚未打开控制会话的连接的路由租约并关闭其传输，拒绝这些连接打开控制会话且不发送 `SETTINGS`。

## 验证与测试入口

- [生产启动测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/WebApplicationStartupSubprocessTest.java)：检查并发初始化和重启后的管理员登录。
- [定时任务装配测试](../../../server/studio/src/test/java/fun/fengwk/kkstudio/studio/ChatSpaceScheduleDispatcherConfigurationTest.java)：核对开关为真、假和属性未提供时的注册条件。
- [数据库生命周期集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimePostgresqlLifecycleIntegrationTest.java)：核对内核停止时 PostgreSQL 通知服务仍运行。
- [执行生命周期测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeLifecycleTest.java)：检查启动恢复、排空顺序、超时与异常处理。

---

上级：[启动装配与停机排空](lifecycle.md) · [Web](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
