package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Servlet view of the typed owner-local Mux request; it deliberately carries no Studio principal.
 */
final class IdeMuxHttpServletRequest extends HttpServletRequestWrapper {
  private final IdeMuxHttpProtocol.Request metadata;
  private final InputStream body;
  private final Map<String, Object> attributes = new ConcurrentHashMap<>();
  private final Map<String, List<String>> headers;
  private final String path;
  private final String query;
  private final Map<String, List<String>> parameters;
  private volatile boolean bodyFinished;

  IdeMuxHttpServletRequest(IdeMuxHttpProtocol.Request metadata, InputStream body) {
    super(emptyRequest());
    this.metadata = metadata;
    this.body = body;
    this.headers = new LinkedHashMap<>(metadata.headers());
    if (metadata.origin() != null && !metadata.origin().isBlank()) {
      this.headers.put("Origin", List.of(metadata.origin()));
    }
    int question = metadata.pathAndQuery().indexOf('?');
    this.path =
        IdeDataPaths.viewBase(this, metadata.environmentId(), metadata.viewId())
            + metadata
                .pathAndQuery()
                .substring(1, question < 0 ? metadata.pathAndQuery().length() : question);
    this.query = question < 0 ? null : metadata.pathAndQuery().substring(question + 1);
    this.parameters = parseParameters(query);
  }

  private static HttpServletRequest emptyRequest() {
    return (HttpServletRequest)
        Proxy.newProxyInstance(
            HttpServletRequest.class.getClassLoader(),
            new Class<?>[] {HttpServletRequest.class},
            (proxy, method, args) -> {
              Class<?> type = method.getReturnType();
              if (type == boolean.class) {
                return false;
              }
              if (type == int.class) {
                return 0;
              }
              if (type == long.class) {
                return 0L;
              }
              return null;
            });
  }

  private static Map<String, List<String>> parseParameters(String raw) {
    Map<String, List<String>> result = new LinkedHashMap<>();
    if (raw != null && !raw.isEmpty()) {
      for (String pair : raw.split("&", -1)) {
        if (pair.isEmpty()) {
          continue;
        }
        int equals = pair.indexOf('=');
        String name = equals < 0 ? pair : pair.substring(0, equals);
        String value = equals < 0 ? "" : pair.substring(equals + 1);
        result.computeIfAbsent(decode(name), ignored -> new ArrayList<>()).add(decode(value));
      }
    }
    return result;
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }

  @Override
  public String getMethod() {
    return metadata.method();
  }

  @Override
  public String getScheme() {
    return metadata.scheme();
  }

  @Override
  public String getServerName() {
    return metadata.host();
  }

  @Override
  public int getServerPort() {
    return metadata.port();
  }

  @Override
  public boolean isSecure() {
    return "https".equals(metadata.scheme());
  }

  @Override
  public String getRequestURI() {
    return path;
  }

  @Override
  public StringBuffer getRequestURL() {
    String host = metadata.host();
    if (host.indexOf(':') >= 0) {
      host = "[" + host + "]";
    }
    int defaultPort = "https".equals(metadata.scheme()) ? 443 : 80;
    String authority = host + (metadata.port() == defaultPort ? "" : ":" + metadata.port());
    return new StringBuffer(metadata.scheme() + "://" + authority + path);
  }

  @Override
  public String getQueryString() {
    return query;
  }

  @Override
  public String getContextPath() {
    return "";
  }

  @Override
  public String getServletPath() {
    return path;
  }

  @Override
  public String getHeader(String name) {
    List<String> values = getHeadersList(name);
    return values.isEmpty() ? null : values.getFirst();
  }

  @Override
  public Enumeration<String> getHeaders(String name) {
    return Collections.enumeration(getHeadersList(name));
  }

  private List<String> getHeadersList(String name) {
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      if (entry.getKey().equalsIgnoreCase(name)) {
        return entry.getValue();
      }
    }
    return List.of();
  }

  @Override
  public Enumeration<String> getHeaderNames() {
    return Collections.enumeration(headers.keySet());
  }

  @Override
  public Cookie[] getCookies() {
    String value = getHeader("Cookie");
    if (value == null) {
      return null;
    }
    String prefix = IdeGatewayConstants.SESSION_COOKIE_NAME + "=";
    for (String part : value.split(";")) {
      String cookie = part.trim();
      if (cookie.startsWith(prefix)) {
        return new Cookie[] {
          new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, cookie.substring(prefix.length()))
        };
      }
    }
    return new Cookie[0];
  }

  // Mux carries no HTTP length; its output FIN delimits even an empty body.
  @Override
  public int getContentLength() {
    return -1;
  }

  @Override
  public long getContentLengthLong() {
    return -1L;
  }

  @Override
  public ServletInputStream getInputStream() {
    return new ServletInputStream() {
      @Override
      public int read() throws IOException {
        int value = body.read();
        if (value < 0) {
          bodyFinished = true;
        }
        return value;
      }

      @Override
      public int read(byte[] bytes, int offset, int length) throws IOException {
        int count = body.read(bytes, offset, length);
        if (count < 0) {
          bodyFinished = true;
        }
        return count;
      }

      @Override
      public boolean isFinished() {
        return bodyFinished;
      }

      @Override
      public void close() {}

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener listener) {
        throw new UnsupportedOperationException("Async servlet reads are not supported");
      }
    };
  }

  boolean bodyConsumed() {
    return bodyFinished;
  }

  void drain() throws IOException {
    if (!bodyFinished) {
      byte[] buffer = new byte[16 * 1024];
      while (getInputStream().read(buffer) >= 0) {}
    }
  }

  @Override
  public Object getAttribute(String name) {
    return attributes.get(name);
  }

  @Override
  public Enumeration<String> getAttributeNames() {
    return Collections.enumeration(attributes.keySet());
  }

  @Override
  public void setAttribute(String name, Object value) {
    if (value == null) {
      attributes.remove(name);
    } else {
      attributes.put(name, value);
    }
  }

  @Override
  public void removeAttribute(String name) {
    attributes.remove(name);
  }

  @Override
  public String getParameter(String name) {
    List<String> values = parameters.get(name);
    return values == null ? null : values.getFirst();
  }

  @Override
  public String[] getParameterValues(String name) {
    List<String> values = parameters.get(name);
    return values == null ? null : values.toArray(String[]::new);
  }

  @Override
  public Enumeration<String> getParameterNames() {
    return Collections.enumeration(parameters.keySet());
  }

  @Override
  public Map<String, String[]> getParameterMap() {
    Map<String, String[]> result = new LinkedHashMap<>();
    parameters.forEach((name, values) -> result.put(name, values.toArray(String[]::new)));
    return Map.copyOf(result);
  }
}
