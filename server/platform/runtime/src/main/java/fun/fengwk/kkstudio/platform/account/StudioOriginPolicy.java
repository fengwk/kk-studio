package fun.fengwk.kkstudio.platform.account;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Enumeration;
import java.util.Locale;

/**
 * IDE 同源网关的源保护策略。浏览器 WS 握手必须提供精确同源的 Origin；HTTP 数据面也接受同源 Fetch Metadata。 对没有这两个头的普通 HTTP 只读请求，精确同源的
 * Referer 可以证明来源。源比较要求 scheme、host、effective port 一致。
 */
public final class StudioOriginPolicy {

  private StudioOriginPolicy() {}

  /** 判断请求是否为 WebSocket Upgrade 请求。 */
  public static boolean isWebSocketUpgrade(HttpServletRequest request) {
    String upgrade = request.getHeader("Upgrade");
    if (upgrade == null || !"websocket".equalsIgnoreCase(upgrade.trim())) {
      return false;
    }
    Enumeration<String> connectionHeaders = request.getHeaders("Connection");
    if (connectionHeaders != null && connectionHeaders.hasMoreElements()) {
      while (connectionHeaders.hasMoreElements()) {
        String header = connectionHeaders.nextElement();
        if (header != null) {
          for (String token : header.split(",")) {
            if ("upgrade".equalsIgnoreCase(token.trim())) {
              return true;
            }
          }
        }
      }
      return false;
    }
    String connection = request.getHeader("Connection");
    if (connection != null) {
      for (String token : connection.split(",")) {
        if ("upgrade".equalsIgnoreCase(token.trim())) {
          return true;
        }
      }
    }
    return false;
  }

  /** 非 WS 的 HTTP 请求准入：所有方法都要求同源声明，OPTIONS 不代理。 */
  public static boolean httpRequestAllowed(HttpServletRequest request) {
    String method = request.getMethod();
    if ("OPTIONS".equalsIgnoreCase(method)) {
      return false;
    }
    String site = request.getHeader("Sec-Fetch-Site");
    if (site != null && !isSameSite(site)) {
      return false;
    }
    String origin = request.getHeader("Origin");
    if (origin != null) {
      return hasExactOrigin(request);
    }
    if (site != null) {
      return true;
    }
    return "http".equalsIgnoreCase(request.getScheme())
        && ("GET".equals(method) || "HEAD".equals(method))
        && hasSameOriginHeader(request, "Referer", true);
  }

  /** 浏览器 WS 握手准入：Origin 必须存在且精确等于本请求的 Studio 同源 Origin。 */
  public static boolean webSocketHandshakeAllowed(HttpServletRequest request) {
    String site = request.getHeader("Sec-Fetch-Site");
    if (site != null && !isSameSite(site)) {
      return false;
    }
    return hasExactOrigin(request);
  }

  public static boolean hasExactOrigin(HttpServletRequest request) {
    return hasSameOriginHeader(request, "Origin", false);
  }

  private static boolean hasSameOriginHeader(
      HttpServletRequest request, String header, boolean allowPathAndQuery) {
    Enumeration<String> values = request.getHeaders(header);
    if (values == null || !values.hasMoreElements()) {
      return false;
    }
    String value = values.nextElement();
    if (values.hasMoreElements()) {
      return false;
    }
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException error) {
      return false;
    }
    if (uri.getUserInfo() != null || uri.getFragment() != null) {
      return false;
    }
    if (!allowPathAndQuery
        && (uri.getQuery() != null || (uri.getPath() != null && !uri.getPath().isEmpty()))) {
      return false;
    }
    return sameOriginExact(uri, request);
  }

  /** Compare the scheme, host and effective port of an already parsed URL. */
  private static boolean sameOriginExact(URI uri, HttpServletRequest request) {
    String scheme = uri.getScheme();
    String host = uri.getHost();
    if (scheme == null || host == null || uri.getRawAuthority().endsWith(":")) {
      return false;
    }
    if (!scheme.equalsIgnoreCase(request.getScheme())) {
      return false;
    }
    if (!host.equalsIgnoreCase(request.getServerName())) {
      return false;
    }
    return effectivePort(uri.getPort(), scheme) == request.getServerPort();
  }

  private static boolean isSameSite(String site) {
    return "same-origin".equalsIgnoreCase(site) || "none".equalsIgnoreCase(site);
  }

  private static int effectivePort(int port, String scheme) {
    if (port != -1) {
      return port;
    }
    String normalized = scheme.toLowerCase(Locale.ROOT);
    return "https".equals(normalized) || "wss".equals(normalized) ? 443 : 80;
  }
}
