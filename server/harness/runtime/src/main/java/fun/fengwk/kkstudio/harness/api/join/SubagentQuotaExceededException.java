package fun.fengwk.kkstudio.harness.api.join;

/**
 * 子代理并发额度（父级并发子任务数或全局并发子代理数）已满，本次派生未创建任何子执行。
 *
 * <p>调用方据此区分「额度满、稍后可重试」与其它准入拒绝。
 */
public final class SubagentQuotaExceededException extends SubagentTaskRejectedException {

  public SubagentQuotaExceededException(String message) {
    super(message);
  }
}
