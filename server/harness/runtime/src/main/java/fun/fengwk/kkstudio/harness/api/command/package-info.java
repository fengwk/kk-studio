/**
 * Thread 邮箱命令的公开值类型：durable command、typed payload 族与派生的生命周期状态。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.api.command.ThreadCommand} 是已分配 durable sequence 的 command
 * 聚合，{@link fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload} 是封闭的 typed payload
 * 族，{@link fun.fengwk.kkstudio.harness.api.command.ThreadCommandType} 与 {@link
 * fun.fengwk.kkstudio.harness.api.command.ThreadCommandState} 分别是它的 discriminator 与派生状态。
 *
 * <p>本包只承载不变量校验与纯派生，不含编码、持久化与 mailbox 应用逻辑；{@code requestHash} 由创建命令的一侧按 raw 请求形态计算后传入，JSON 形态与
 * hash 推导在 {@code fun.fengwk.kkstudio.harness.codec}，持久化接口在 {@code
 * fun.fengwk.kkstudio.harness.spi.store.CommandStore}，harvest 归约与执行状态机在 {@code
 * fun.fengwk.kkstudio.harness.runtime}。
 */
package fun.fengwk.kkstudio.harness.api.command;
