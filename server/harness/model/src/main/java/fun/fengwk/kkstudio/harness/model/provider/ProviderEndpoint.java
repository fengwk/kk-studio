package fun.fengwk.kkstudio.harness.model.provider;

import java.net.URI;
import java.util.Locale;

/**
 * Provider 基础地址（baseUrl）的统一校验与主机匹配。
 *
 * <p>合法地址必须是带主机的 http 或 https URI，不含用户信息、查询参数或片段；异常只描述规则，不回显地址。
 */
public final class ProviderEndpoint {

  static final String OPENAI_HOST = "api.openai.com";
  static final String ANTHROPIC_HOST = "api.anthropic.com";
  static final String GOOGLE_HOST = "generativelanguage.googleapis.com";

  private ProviderEndpoint() {}

  /** 校验并返回协议名小写、去掉尾部斜杠的基础地址；IPv6、端口与已转义路径原样保留。 */
  public static URI parse(String endpoint) {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("endpoint must not be blank");
    }
    URI uri;
    try {
      uri = URI.create(endpoint);
    } catch (IllegalArgumentException exception) {
      throw new IllegalArgumentException("endpoint is not a valid URI");
    }
    String scheme = uri.getScheme();
    if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
      throw new IllegalArgumentException("endpoint scheme must be http or https");
    }
    String rawAuthority = uri.getRawAuthority();
    if (uri.getRawUserInfo() != null || (rawAuthority != null && rawAuthority.contains("@"))) {
      throw new IllegalArgumentException("endpoint must not contain user-info");
    }
    if (uri.getRawQuery() != null) {
      throw new IllegalArgumentException("endpoint must not contain query");
    }
    if (uri.getRawFragment() != null) {
      throw new IllegalArgumentException("endpoint must not contain fragment");
    }
    if (uri.getHost() == null || uri.getHost().isBlank()) {
      throw new IllegalArgumentException("endpoint must contain a valid host");
    }
    int port = uri.getPort();
    if (rawAuthority.endsWith(":") || port == 0 || port > 65535) {
      throw new IllegalArgumentException("endpoint port must be between 1 and 65535");
    }
    String rawPath = uri.getRawPath();
    while (rawPath.endsWith("/")) {
      rawPath = rawPath.substring(0, rawPath.length() - 1);
    }
    return URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + rawAuthority + rawPath);
  }

  /**
   * 比较地址主机是否匹配任一目标域名（忽略大小写）。
   *
   * <p>地址为 {@code null} 或空白时返回 {@code false}；非空地址须符合 {@link #parse} 规则。
   */
  public static boolean hasHost(String endpoint, String... expectedHosts) {
    if (endpoint == null || endpoint.isBlank()) {
      return false;
    }
    String host = parse(endpoint).getHost();
    for (String expected : expectedHosts) {
      if (host.equalsIgnoreCase(expected)) {
        return true;
      }
    }
    return false;
  }
}
