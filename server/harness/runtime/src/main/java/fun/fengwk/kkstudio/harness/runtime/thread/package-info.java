/**
 * Canonical Thread domain：持久化 Thread 当前状态、live/historical 分类与命令邮箱。
 *
 * <p>类型对齐 PostgreSQL {@code harness_thread}。{@link
 * fun.fengwk.kkstudio.harness.api.thread.ThreadState} 是目标 {@code harness_thread} 的持久化当前状态：它保存 head
 * cursor、YOLO policy、执行控制（{@code ThreadExecutionControl}）、输入水位、Command sequence 与对外 version，不复制
 * Environment/Agent/Model 等 Entry branch facts，也不保存对外 runtime status、open turn、epoch 或 processor
 * lease。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext} 与 {@link
 * fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextClassifier} 是纯、非持久化的 Thread
 * live/historical 适用性分类：分类器以当前 ThreadState + {@link
 * fun.fengwk.kkstudio.harness.api.history.EntryCurrentState} + 非 null 的 Driver 状态视图（{@link
 * fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState}，无 Driver 活动时为 {@code
 * DriverActivity.NONE} 实现）+ 仅在当前 head 为 ASSISTANT Message 且有 open turn 时加载的 Tool siblings 为输入，不接触
 * Store、不产生锁，返回唯一的 {@link fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext} 上下文（terminal
 * apply / Work-only 挂起 / continuation / 输入或静止），经 {@code ThreadContext.liveStateOf} 映射为对外的 {@link
 * fun.fengwk.kkstudio.harness.api.thread.ThreadLiveState}；对外 {@link
 * fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus} 另由 {@code ExecutionActivity}
 * 结合执行控制、子任务、输入需求与未确认退出计算。不变量被破坏的形状抛 {@link IllegalStateException}。ThreadProcessor 与 root 包的
 * HarnessRuntime 控制面通过共享的锁定上下文辅助（ {@code
 * fun.fengwk.kkstudio.harness.runtime.ThreadContextLock}）使用同一分类作为适用性事实源，控制面先锁 Thread（以及需要的
 * Commands）再锁 Driver 私有行/Tool，分类结果不会漂移。
 *
 * <p>{@code fun.fengwk.kkstudio.harness.runtime.thread.command} 包承载 Command mailbox 的持久化
 * payload、batch 与 harvest reducer。面向具体执行后端的请求投影与校验属于 Driver，而非 Thread 域。
 */
package fun.fengwk.kkstudio.harness.runtime.thread;
