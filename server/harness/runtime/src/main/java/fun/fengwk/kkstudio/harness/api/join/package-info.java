/**
 * Subagent 委派的公开契约：一次源命令的不可变 join 凭据、结算后的只读结果凭据与其渲染结果。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.api.join.ThreadJoin} 冻结子 Thread、源 command sequence 与终止
 * Entry，并由自身方法单向推进匹配、提醒与交付；{@link fun.fengwk.kkstudio.harness.api.join.JoinDelivery}
 * 决定结算后谁被通知，{@link fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome} 是结果凭据的终态。 {@link
 * fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt} 从已匹配的 join 投影调用方可见结果， {@link
 * fun.fengwk.kkstudio.harness.api.history.NotificationText} 从结构化任务回执渲染父 Thread 接收的完成消息。
 *
 * <p>{@link fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest} 承载 task 委派参数解析与目标子 Thread
 * 派生身份，{@link fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart} 携带开始新任务的准入事实与输入构造器，{@link
 * fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt} 是接受回执；{@link
 * fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException} 与 {@link
 * fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException} 区分确定拒绝与额度不足。
 *
 * <p>持久化、入队与交付标记、历史投影都在 runtime 侧实现；本包不接触 Store、Driver 或 Work。
 */
package fun.fengwk.kkstudio.harness.api.join;
