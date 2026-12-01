package fun.fengwk.kkstudio.platform.orchestration;

/** Shared validation and combination of the configured and provider protocol image-count limits. */
public final class ImageCountLimit {

  private ImageCountLimit() {}

  public static int effectiveLimit(int configuredLimit, Integer protocolLimit) {
    if (configuredLimit <= 0) {
      throw new IllegalStateException("maxImagesPerRequest must be positive");
    }
    if (protocolLimit == null) {
      return configuredLimit;
    }
    if (protocolLimit <= 0) {
      throw new IllegalArgumentException("protocolMaxImages must be positive");
    }
    return Math.min(configuredLimit, protocolLimit);
  }
}
