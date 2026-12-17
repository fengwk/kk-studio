package fun.fengwk.kkstudio.platform.storage.service;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.Set;

/** 校验客户端声明的图片尺寸；格式只由实际上传字节的声明 MIME 表达。 */
final class StorageUploadImageMetadata {

  private static final Set<String> IMAGE_TYPES =
      Set.of("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif");

  private StorageUploadImageMetadata() {}

  /** 用户直传图片必须声明完整尺寸，服务端 staging 可不声明。 */
  static Facts validate(
      String mediaType,
      Integer originalWidth,
      Integer originalHeight,
      Integer storedWidth,
      Integer storedHeight,
      boolean requireImageMetadata) {
    boolean hasDimensions =
        originalWidth != null
            || originalHeight != null
            || storedWidth != null
            || storedHeight != null;
    if (!hasDimensions && !(requireImageMetadata && mediaType.startsWith("image/"))) {
      return null;
    }
    if (!IMAGE_TYPES.contains(mediaType)) {
      throw DomainException.validation(
          "mediaType", "image dimensions require a supported image MIME type");
    }
    if (originalWidth == null
        || originalHeight == null
        || storedWidth == null
        || storedHeight == null) {
      throw DomainException.validation(
          "storedWidth", "all four image dimensions must be provided together");
    }
    if (originalWidth <= 0 || originalHeight <= 0 || storedWidth <= 0 || storedHeight <= 0) {
      throw DomainException.validation("storedWidth", "image dimensions must be positive");
    }
    long originalPixels = (long) originalWidth * originalHeight;
    long storedPixels = (long) storedWidth * storedHeight;
    if (originalPixels > 40_000_000L || storedPixels > originalPixels) {
      throw DomainException.validation(
          "storedWidth", "image dimensions exceed the supported range");
    }
    return new Facts(originalWidth, originalHeight, storedWidth, storedHeight);
  }

  record Facts(int originalWidth, int originalHeight, int storedWidth, int storedHeight) {}
}
