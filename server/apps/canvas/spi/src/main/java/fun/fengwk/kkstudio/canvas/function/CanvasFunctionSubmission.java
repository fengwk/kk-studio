package fun.fengwk.kkstudio.canvas.function;

import java.util.Map;

/** 一次外部提交：Runtime 先持久化 {@code SUBMITTING} 再调用，每个 Run 最多执行一次。 */
@FunctionalInterface
public interface CanvasFunctionSubmission {

  /**
   * 创建外部任务，返回查询它所需的完整 adapter state。
   *
   * <p>Runtime 在同一事务内写入返回值与 {@code SUBMITTED}。下面两种以外的异常按结果不明处理。
   *
   * @throws CanvasFunctionNotSubmittedException 能证明任务未创建
   * @throws CanvasFunctionUnknownException 无法判断任务是否已创建
   */
  Map<String, Object> submit();
}
