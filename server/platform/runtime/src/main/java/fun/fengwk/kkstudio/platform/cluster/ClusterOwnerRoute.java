package fun.fengwk.kkstudio.platform.cluster;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 一个 Environment 当前 READY owner 的路由快照：目标节点实例 UUID、可达内部 origin 与本节点标志。
 *
 * <p>即使 {@code local} 为 true，该快照也必须来自「数据库现在时确认 READY 且租约未过期」的连接行；{@code local} 只表示无需跨节点 转发。非 local
 * 路由一定携带可达的内部 origin；本地路由的 {@code internalUrl} 允许为 null。
 */
public record ClusterOwnerRoute(UUID nodeInstanceId, URI internalUrl, boolean local) {

  public ClusterOwnerRoute {
    nodeInstanceId = Objects.requireNonNull(nodeInstanceId, "nodeInstanceId");
    if (!local) {
      internalUrl = Objects.requireNonNull(internalUrl, "internalUrl");
    }
  }

  /** 本节点即 owner 的本地路由。 */
  public static ClusterOwnerRoute local(UUID nodeInstanceId) {
    return new ClusterOwnerRoute(nodeInstanceId, null, true);
  }

  /** 远端 owner 的单跳路由。 */
  public static ClusterOwnerRoute remote(UUID nodeInstanceId, URI internalUrl) {
    return new ClusterOwnerRoute(nodeInstanceId, internalUrl, false);
  }

  /** 已登记的 origin 只有裸 https origin 才能产生路由；其它 scheme、非法形状与非法 URI 都返回空。 */
  public static Optional<URI> parseInternalOrigin(String raw) {
    URI uri;
    try {
      uri = new URI(raw);
    } catch (URISyntaxException error) {
      return Optional.empty();
    }
    String scheme = uri.getScheme();
    if (scheme == null || !scheme.equalsIgnoreCase("https")) {
      return Optional.empty();
    }
    if (uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null) {
      return Optional.empty();
    }
    String path = uri.getPath();
    if (path != null && !path.isEmpty() && !path.equals("/")) {
      return Optional.empty();
    }
    return Optional.of(URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + uri.getAuthority()));
  }
}
