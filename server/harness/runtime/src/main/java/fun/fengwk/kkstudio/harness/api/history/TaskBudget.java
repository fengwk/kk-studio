package fun.fengwk.kkstudio.harness.api.history;

/** TASK_BUDGET 通知的结构化内容：已用步数与预算上限。 */
public record TaskBudget(int used, int budget) {

  public TaskBudget {
    if (used < 0) {
      throw new IllegalArgumentException("used must not be negative");
    }
    if (budget <= 0) {
      throw new IllegalArgumentException("budget must be positive");
    }
  }
}
