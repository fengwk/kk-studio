package fun.fengwk.kkstudio.canvas.function;

/**
 * Run 的外部提交事实，由 Runtime 在事务内持久化，adapter 只读取。
 *
 * <p>{@code PENDING} 表示没有创建过外部任务，包含准备阶段与只在本地计算的函数，可重复执行与移交。{@code SUBMITTING} 表示提交意图已落库、外部提交结果尚未确认，
 * 崩溃恢复不得再次提交，只能等待人工核查；{@code SUBMITTED} 表示外部任务身份已可查询，恢复时只查询原任务。
 */
public enum CanvasFunctionSubmitState {
  PENDING,
  SUBMITTING,
  SUBMITTED
}
