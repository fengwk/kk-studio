package fun.fengwk.kkstudio.harness.model.provider;

/** Provider 流事件接收器：所有回调都在发起调用的线程上顺序发生，完成和失败互斥且至多发生一次。 */
public interface ProviderStreamHandler {

  /** 接收一个非终止增量事件。 */
  void onEvent(ProviderStreamEvent event);

  /**
   * 接收完整终止响应与可选的 native replay 状态。
   *
   * <p>唯一的成功终态入口：完成事实整体交付，调用方无需也不应再从 response 重建 replay 状态。
   */
  void onComplete(ProviderCompletion completion);

  /** 接收分类后的不可恢复终止错误。 */
  void onError(ProviderException error);
}
