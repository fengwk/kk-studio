package fun.fengwk.kkstudio.platform.harness.read;

/** 平台侧读取操作确定性失败异常，最终映射为模型可见的工具错误结果。 */
public class PlatformReadException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public PlatformReadException(String message) {
    super(message);
  }

  public PlatformReadException(String message, Throwable cause) {
    super(message, cause);
  }
}
