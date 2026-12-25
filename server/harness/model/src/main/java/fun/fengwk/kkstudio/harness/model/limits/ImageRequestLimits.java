package fun.fengwk.kkstudio.harness.model.limits;

/**
 * 图片内联限制。
 *
 * <p>口径：{@code singleEncodedBytes} 为单张图片 Base64 编码后字节；{@code totalBytes} 为一个请求全部图片的合计字节；{@code
 * maxCount} 为单请求图片数量上限。全部字段可空，null 表示未知，未知即缺省、不补默认值。
 *
 * @param singleEncodedBytes 单张 Base64 编码后字节上限，或 null
 * @param totalBytes 单请求全部图片合计字节上限，或 null
 * @param maxCount 单请求图片数量上限，或 null
 */
public record ImageRequestLimits(Long singleEncodedBytes, Long totalBytes, Integer maxCount) {

  /** 全字段未知的共享实例。 */
  public static final ImageRequestLimits UNKNOWN = new ImageRequestLimits(null, null, null);

  public ImageRequestLimits {
    requirePositive(singleEncodedBytes, "singleEncodedBytes");
    requirePositive(totalBytes, "totalBytes");
    requirePositive(maxCount, "maxCount");
  }

  private static void requirePositive(Number value, String name) {
    if (value != null && value.longValue() <= 0) {
      throw new IllegalArgumentException(name + " must be positive when present");
    }
  }

  /** 全部字段都未知时返回 {@code true}。 */
  public boolean unknown() {
    return singleEncodedBytes == null && totalBytes == null && maxCount == null;
  }
}
