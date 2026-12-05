package fun.fengwk.kkstudio.platform.cluster;

/** 内部请求认证失败；消息固定且绝不携带秘密，供 web 层映射为 401。 */
public class ClusterInternalAuthenticationException extends RuntimeException {

  /** The signature is valid, but it names a different node. */
  public static final class WrongTarget extends ClusterInternalAuthenticationException {
    public WrongTarget() {
      super("internal authentication target mismatch");
    }
  }

  public ClusterInternalAuthenticationException(String message) {
    super(message);
  }
}
