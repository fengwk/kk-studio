package fun.fengwk.kkstudio.canvas.function;

/**
 * Run 的外部提交事实，由 Runtime 在事务内持久化，adapter 只读取。
 *
 * <p>{@code PENDING} 是尚未进入外部提交窗口的 Run，包含准备阶段；准备阶段可重复执行与移交。{@code SUBMITTING} 表示提交意图已落库、外部提交结果尚未确认，
 * 崩溃恢复不得再次提交，只能等待人工核查；{@code SUBMITTED} 表示外部任务身份已可查询，恢复时只查询原任务。
 */
public enum CanvasFunctionSubmitState {
  PENDING,
  SUBMITTING,
  SUBMITTED
}
