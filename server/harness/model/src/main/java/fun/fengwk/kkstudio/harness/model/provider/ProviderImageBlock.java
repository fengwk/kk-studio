package fun.fengwk.kkstudio.harness.model.provider;

/** 图片内容；source 保存 URI（包括合法 data URI），由协议编码器按 URI 解释。 */
public record ProviderImageBlock(String mediaType, String source) implements ProviderContentBlock {

  public ProviderImageBlock {
    mediaType = requireNonBlank(mediaType, "mediaType");
    source = requireNonBlank(source, "source");
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
