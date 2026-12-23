package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.platform.account.StudioOriginPolicy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Enforces the IDE hostname boundary before IDE document routing. */
@Component
@Order(IdeGatewayFilter.ORDER)
public final class IdeGatewayFilter extends OncePerRequestFilter {

  public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

  private static final Pattern ROUTE_PATTERN =
      Pattern.compile(
          "^"
              + Pattern.quote(IdeGatewayConstants.ROUTE_PREFIX)
              + "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(/.*)?$");
  private static final Pattern RESOURCE_SUFFIX =
      Pattern.compile("[A-Za-z0-9._@+~-]+(?:/[A-Za-z0-9._@+~-]+)*");
  private static final String IMMUTABLE_CACHE = "public, max-age=31536000, immutable";

  private final IdeGatewayDataPlane dataPlane;
  private final IdeGatewayOrigins origins;

  public IdeGatewayFilter(IdeGatewayDataPlane dataPlane, IdeGatewayOrigins origins) {
    this.dataPlane = Objects.requireNonNull(dataPlane, "dataPlane");
    this.origins = Objects.requireNonNull(origins, "origins");
  }

  @Override
  protected boolean shouldNotFilterErrorDispatch() {
    return false;
  }

  @Override
  protected void doFilterNestedErrorDispatch(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (!isIdeHost(request)) {
      chain.doFilter(request, response);
    }
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String path = relativePath(request);
    boolean ideHost = isIdeHost(request);
    if (ideHost) {
      if (request.getDispatcherType() == DispatcherType.ERROR) {
        return;
      }
      if (StudioOriginPolicy.isWebSocketUpgrade(request)) {
        reject(response);
        return;
      }
      if (isIdeStaticNamespace(path)) {
        serveStatic(path, request, response);
        return;
      }
      if (!path.startsWith(IdeGatewayConstants.ROUTE_PREFIX)) {
        reject(response);
        return;
      }
    } else if (isIdePath(path) || isIdeStaticNamespace(path)) {
      reject(response);
      return;
    } else {
      chain.doFilter(request, response);
      return;
    }

    Matcher matcher = ROUTE_PATTERN.matcher(path);
    if (!matcher.matches()) {
      reject(response);
      return;
    }

    EnvironmentId environmentId;
    try {
      environmentId = EnvironmentId.parse(matcher.group(1));
    } catch (IllegalArgumentException error) {
      reject(response);
      return;
    }

    String remainder = matcher.group(2);
    if (remainder == null) {
      reject(response);
      return;
    }
    String query = request.getQueryString();
    String tail = remainder.substring(1);
    int slash = tail.indexOf('/');
    String viewSegment = slash < 0 ? tail : tail.substring(0, slash);
    UUID viewId;
    try {
      viewId = Uuids.parseCanonical(viewSegment, "viewId");
    } catch (IllegalArgumentException error) {
      reject(response);
      return;
    }
    if (slash < 0) {
      String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
      String location =
          contextPath + IdeGatewayConstants.ROUTE_PREFIX + environmentId + "/" + viewId + "/";
      if (query != null && !query.isEmpty()) {
        location += "?" + query;
      }
      response.setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
      response.setHeader("Location", location);
      return;
    }

    String viewPath = tail.substring(slash);
    String rawPathAndQuery = (query == null || query.isEmpty()) ? viewPath : viewPath + "?" + query;
    dataPlane.handleBrowserTraffic(environmentId, viewId, rawPathAndQuery, request, response);
  }

  private boolean isIdeHost(HttpServletRequest request) {
    String configuredOrigin = origins.configuredOrigin();
    return configuredOrigin != null
        && configuredOrigin.equals(IdeGatewayOrigins.requestOrigin(request));
  }

  private void serveStatic(String path, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())) {
      response.setHeader("Allow", "GET, HEAD");
      response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
      return;
    }
    String staticBase = origins.staticBase() == null ? null : origins.staticBase() + "/lib/vscode";
    if (staticBase == null || !path.startsWith(staticBase + "/")) {
      reject(response);
      return;
    }
    String suffix = path.substring(staticBase.length() + 1);
    if (!RESOURCE_SUFFIX.matcher(suffix).matches()) {
      reject(response);
      return;
    }
    for (String segment : suffix.split("/")) {
      if (".".equals(segment) || "..".equals(segment)) {
        reject(response);
        return;
      }
    }
    ClassPathResource resource = new ClassPathResource(path.substring("/".length()));
    if (!resource.exists() || !resource.isReadable()) {
      reject(response);
      return;
    }
    long length;
    try {
      length = resource.contentLength();
    } catch (IOException error) {
      reject(response);
      return;
    }
    response.setHeader("Cache-Control", IMMUTABLE_CACHE);
    String contentType = request.getServletContext().getMimeType(suffix);
    if (contentType != null) {
      response.setContentType(contentType);
    }
    response.setContentLengthLong(length);
    if ("HEAD".equals(request.getMethod())) {
      return;
    }
    try (InputStream input = resource.getInputStream()) {
      input.transferTo(response.getOutputStream());
    }
  }

  private static boolean isIdePath(String path) {
    return path.equals("/ide") || path.startsWith(IdeGatewayConstants.ROUTE_PREFIX);
  }

  private static boolean isIdeStaticNamespace(String path) {
    return path.equals("/ide-static") || path.startsWith("/ide-static/");
  }

  private static String relativePath(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String contextPath = request.getContextPath();
    if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
      return uri.substring(contextPath.length());
    }
    return uri;
  }

  private static void reject(HttpServletResponse response) throws IOException {
    response.sendError(HttpServletResponse.SC_NOT_FOUND);
  }
}
