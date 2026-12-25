package fun.fengwk.kkstudio.harness.builtin.port.store;

/**
 * 模型组逻辑调用在 durable invocation 上已确认的进度。
 *
 * <p>{@code memberIndex} 是当前成员（0 起）；此前成员都已在该逻辑调用内被淘汰。{@code memberAttempts} 只统计当前成员的普通尝试次数，
 * 切换成员时归零；全局 {@code ModelInvocation.attempt} 仍作为所有真实上游 attempt 的审计序号递增。组身份与版本只保存在冻结的 {@link
 * ModelRequestSpec#groupExecution()} 中。
 */
public record ModelGroupProgress(int memberIndex, int memberAttempts) {

  public ModelGroupProgress {
    if (memberIndex < 0) {
      throw new IllegalArgumentException("memberIndex must not be negative");
    }
    if (memberAttempts < 0) {
      throw new IllegalArgumentException("memberAttempts must not be negative");
    }
  }

  public ModelGroupProgress retryCurrent() {
    return new ModelGroupProgress(memberIndex, memberAttempts + 1);
  }

  public ModelGroupProgress nextMember() {
    return new ModelGroupProgress(memberIndex + 1, 0);
  }
}
