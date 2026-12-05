/**
 * 纯 Thread command mailbox 协议与确定性 harvest reducer。
 *
 * <p>本包拥有 typed command 值、入队 batch CAS 事实、派生的 command state 以及 branch/Thread policy 归约。 Branch
 * settings 包含 agent 与 execution selection；Environment 和 cwd 来自回合冻结的会话放置。内部命令可以使用 {@code
 * SET_EXECUTION} 配置前缀。本包不负责持久化 command，也不执行第二个 Thread loop。
 */
package fun.fengwk.kkstudio.harness.runtime.thread.command;
