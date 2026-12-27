package fun.fengwk.kkstudio.web.events;

/**
 * 浏览器事件通道的软策略配置。
 *
 * <p>由 {@link ApplicationEventConfiguration} 从当前 SystemSettings.Advanced 快照构造：queueCapacity 对应
 * {@code applicationEventQueueCapacity}（既是每流发送队列消息容量，也是 Hub 单订阅/建立期缓冲上限），maxBytes 对应 {@code
 * applicationEventMaxBytes}，sendTimeoutMillis 对应 {@code applicationEventSendTimeoutMillis}，
 * heartbeatIntervalMillis 对应 {@code applicationEventHeartbeatIntervalMillis}。每条连接使用其建立时的配置快照。
 *
 * @param queueCapacity 每条 events 流的发送队列容量（>0）
 * @param maxBytes 单帧预算（另受浏览器 16 MiB 硬上限约束）及每流待发 UTF-8 正文总预算（>0）
 * @param sendTimeoutMillis 事件消息写入或 WebSocket 承载写入的超时（>0）
 * @param heartbeatIntervalMillis server 端 heartbeat 间隔（>0）
 */
public record ApplicationEventSettings(
    int queueCapacity, long maxBytes, long sendTimeoutMillis, long heartbeatIntervalMillis) {

  public ApplicationEventSettings {
    if (queueCapacity <= 0) {
      throw new IllegalArgumentException("applicationEvent queueCapacity must be positive");
    }
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("applicationEvent maxBytes must be positive");
    }
    if (sendTimeoutMillis <= 0) {
      throw new IllegalArgumentException("applicationEvent sendTimeoutMillis must be positive");
    }
    if (heartbeatIntervalMillis <= 0) {
      throw new IllegalArgumentException(
          "applicationEvent heartbeatIntervalMillis must be positive");
    }
  }
}
