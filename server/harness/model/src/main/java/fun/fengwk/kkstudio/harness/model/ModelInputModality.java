package fun.fengwk.kkstudio.harness.model;

/** 模型能够接收的输入模态。 */
public enum ModelInputModality {
  TEXT,
  IMAGE,
  AUDIO,
  VIDEO,
  DOCUMENT;

  /** 媒体类型到输入模态的映射；不能作为媒体发送的类型返回 {@code null}，DOCUMENT 只接受 {@code application/pdf}。 */
  public static ModelInputModality fromMediaType(String mediaType) {
    if (mediaType == null) {
      return null;
    }
    if (mediaType.startsWith("image/")) {
      return IMAGE;
    }
    if (mediaType.startsWith("audio/")) {
      return AUDIO;
    }
    if (mediaType.startsWith("video/")) {
      return VIDEO;
    }
    // DOCUMENT 只接受 PDF：不做通用 document 编造。
    if ("application/pdf".equals(mediaType)) {
      return DOCUMENT;
    }
    return null;
  }
}
