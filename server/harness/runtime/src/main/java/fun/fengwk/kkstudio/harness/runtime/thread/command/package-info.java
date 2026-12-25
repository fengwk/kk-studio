/**
 * 纯 Thread command mailbox 协议与命令值类型。
 *
 * <p>本包拥有 typed command 值、入队 batch CAS 事实与派生的 command state。 Branch settings 包含 agent 与 execution
 * selection；Environment 和 cwd 来自回合冻结的会话放置。本包不负责持久化 command，也不执行第二个 Thread loop。
 */
package fun.fengwk.kkstudio.harness.runtime.thread.command;
