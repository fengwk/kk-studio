package fun.fengwk.kkstudio.harness.model.limits;

/**
 * 一次 Provider 请求的已计量限制快照。
 *
 * <p>全部字段可空：null 表示该端点的该项限制未知，未知即缺省，不补默认值；发送方只对已知项执行发送前检查， 未知项依赖上游拒绝后的分类。{@code bodyMaxBytes} 是
 * BODY 口径（最终 UTF-8 请求体）。预设依据与核对时间记录在预设定义处。
 */
public record RequestLimits(
    Long bodyMaxBytes, ImageRequestLimits image, DocumentRequestLimits document) {

  public RequestLimits {
    requirePositive(bodyMaxBytes, "bodyMaxBytes");
    image = image == null ? ImageRequestLimits.UNKNOWN : image;
    document = document == null ? DocumentRequestLimits.UNKNOWN : document;
  }

  private static void requirePositive(Long value, String name) {
    if (value != null && value <= 0) {
      throw new IllegalArgumentException(name + " must be positive when present");
    }
  }
}
