package fun.fengwk.kkstudio.plugin.minimaxmavis;

/** 请求没有发出，因此服务端不可能处理过它。 */
public final class MavisRequestNotSentException extends MavisTransportException {

  public MavisRequestNotSentException(String message) {
    super(message);
  }
}
