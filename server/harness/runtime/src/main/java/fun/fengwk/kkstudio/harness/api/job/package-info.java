/**
 * 后台任务的只读公共投影。
 *
 * <p>任务没有统一的持久表：云端子任务来自 {@code ThreadJoin} 与子 Thread，本地任务来自 Local Driver 的私有执行日志。本包只定义投影的值类型， 不接触
 * Store、Driver 或 Work。
 */
package fun.fengwk.kkstudio.harness.api.job;
