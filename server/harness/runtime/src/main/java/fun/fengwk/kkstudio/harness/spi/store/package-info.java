/**
 * 单一持久化存储边界。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.spi.store.HarnessStore} 是唯一的 Store 根，{@link
 * fun.fengwk.kkstudio.harness.spi.store.HarnessStore.Transaction} 是唯一的 typed transaction
 * handle。这里不是 Repository / Specification / generic save / UnitOfWork 框架：没有业务 use-case 方法；Entry 是
 * append-only 不可变记录，Session 仅 {@code updateSession} 可更新显示名称（id / createdAt 不可变）， Thread / Command /
 * Invocation / Work 更新只允许修改 current state。事务、锁定与唯一性约定见 {@link
 * fun.fengwk.kkstudio.harness.spi.store.HarnessStore} 接口 javadoc。
 *
 * <p>多实体事务须遵守 {@link HarnessStore} 的锁序；后台任务锁位于 ToolInvocation 与 Work 之间，见 {@link ShellJobStore}。单实体
 * heartbeat 类调度事务只锁 Work。
 *
 * <p>Thread / ToolInvocation 等更新必须通过 aggregate 共享 transition validation （{@code
 * ThreadState.validateTransition} / {@code ToolInvocation.validateTransition}，Driver
 * 私有行由其自身校验保证）：直接 record 构造只允许用于 persistence decode，非法状态机跳跃与 terminal 回退/改写不能进入 store。Work 的 {@code
 * requiredEnvironmentId} 在首次创建时冻结并在调度状态跃迁中完整保留，claim 阶段由存储实现按节点 READY 租约实施路由围栏。
 */
package fun.fengwk.kkstudio.harness.spi.store;
