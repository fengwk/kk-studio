package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.uri.UrlEncoding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeReadViewDTO;
import fun.fengwk.kkstudio.ide.view.IdeUuids;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

/**
 * 内部 IDE REST 的路径契约，供跨节点客户端与内部 controller 共用，避免两侧路径漂移。
 *
 * <p>元数据命令走 {@code /views} 子路径；复用数据面的内部路径由 Web gateway 定义并复用平台集群认证。
 */
public final class IdeInternalPaths {

  /** 内部 IDE 元数据前缀。 */
  public static final String INTERNAL_IDE_PREFIX = "/internal/ide/environments";

  /** 内部 IDE 元数据请求/回执体的硬上限（字节）；请求与响应都必须严格按此上限读取，超出即 fail-closed。 */
  public static final int MAX_METADATA_BODY_BYTES = 16 * 1024;

  private IdeInternalPaths() {}

  public static String environmentPrefix(EnvironmentId environmentId) {
    return INTERNAL_IDE_PREFIX + "/" + environmentId;
  }

  public static String viewsPath(EnvironmentId environmentId) {
    return environmentPrefix(environmentId) + "/views";
  }

  public static String openViewPath(EnvironmentId environmentId, String viewId) {
    return viewsPath(environmentId) + "/" + viewId;
  }

  public static String viewPath(
      EnvironmentId environmentId, String viewId, EnvironmentIdeReadViewDTO request) {
    StringBuilder path =
        new StringBuilder(viewsPath(environmentId))
            .append('/')
            .append(viewId)
            .append("?browserSessionId=")
            .append(
                UrlEncoding.encode(requireUuid(request.getBrowserSessionId(), "browserSessionId")))
            .append("&eventNodeId=")
            .append(UrlEncoding.encode(requireUuid(request.getEventNodeId(), "eventNodeId")))
            .append("&connectionId=")
            .append(UrlEncoding.encode(requireUuid(request.getConnectionId(), "connectionId")))
            .append("&claimId=")
            .append(UrlEncoding.encode(requireUuid(request.getClaimId(), "claimId")));
    if (request.getExpectedDaemonInstanceId() != null) {
      path.append("&expectedDaemonInstanceId=")
          .append(
              UrlEncoding.encode(
                  requireNonBlank(
                      request.getExpectedDaemonInstanceId(), "expectedDaemonInstanceId")));
    }
    return path.toString();
  }

  /**
   * Append authenticated caller identity to the canonical path so it is covered by the HMAC
   * signature.
   */
  public static String withPrincipal(String path, StudioPrincipal principal) {
    if (principal == null) {
      throw new NullPointerException("principal");
    }
    String separator = path.contains("?") ? "&" : "?";
    return path
        + separator
        + "principalUserId="
        + UrlEncoding.encode(principal.userId().toString())
        + "&principalUsername="
        + UrlEncoding.encode(principal.username())
        + "&principalRole="
        + UrlEncoding.encode(principal.role().name());
  }

  private static String requireUuid(String value, String field) {
    if (value == null) {
      throw DomainException.validation("environment", field + " is required");
    }
    return IdeUuids.requireInput(value, field).toString();
  }

  private static String requireNonBlank(String value, String field) {
    if (value.isBlank()) {
      throw DomainException.validation("environment", field + " must not be blank");
    }
    return value;
  }

  public static String directoryPath(EnvironmentId environmentId, String viewId) {
    return viewsPath(environmentId) + "/" + viewId + "/directory";
  }

  public static String terminalPath(EnvironmentId environmentId, String viewId) {
    return viewsPath(environmentId) + "/" + viewId + "/focus-terminal";
  }

  public static String closePath(EnvironmentId environmentId, String viewId) {
    return viewsPath(environmentId) + "/" + viewId + "/close";
  }

  public static String attachmentPath(
      EnvironmentId environmentId, String viewId, String sessionId, String resourceId) {
    return viewsPath(environmentId) + "/" + viewId + "/attachments/" + sessionId + "/" + resourceId;
  }

  public static String mobileLayoutPath(EnvironmentId environmentId, String viewId) {
    return viewsPath(environmentId) + "/" + viewId + "/apply-mobile-layout";
  }
}
