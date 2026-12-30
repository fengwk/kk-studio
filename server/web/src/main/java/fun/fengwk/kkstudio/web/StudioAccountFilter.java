package fun.fengwk.kkstudio.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer.PathSegment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.util.ServletRequestPathUtils;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioOriginPolicy;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.io.IOException;
import java.util.regex.Pattern;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class StudioAccountFilter extends OncePerRequestFilter {
  private static final Pattern HOST_SCRIPTS =
      Pattern.compile("/api/platform/environments/[1-9][0-9]{0,18}/(?:install|uninstall)-script");
  private final StudioAccountService accounts;
  private final HandlerExceptionResolver problems;

  public StudioAccountFilter(
      StudioAccountService accounts,
      @Qualifier("handlerExceptionResolver") HandlerExceptionResolver problems) {
    this.accounts = accounts;
    this.problems = problems;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    var parsed = ServletRequestPathUtils.parseAndCache(request);
    StringBuilder normalized = new StringBuilder();
    for (var element : parsed.pathWithinApplication().elements()) {
      if (element instanceof PathSegment segment) {
        normalized.append(segment.valueToMatch());
      } else {
        normalized.append(element.value());
      }
    }
    String path = normalized.toString();
    boolean api = under(path, "/api");
    if (api) {
      response.setHeader("Cache-Control", "no-store");
    }
    boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
    if (("POST".equals(request.getMethod()) && path.equals("/api/daemon/bind"))
        || (read && HOST_SCRIPTS.matcher(path).matches())) {
      chain.doFilter(request, response);
      return;
    }
    boolean socket = path.equals(ClientWebSocketHandler.PATH);
    boolean login = "POST".equals(request.getMethod()) && path.equals("/api/auth/login");
    if (!api && !socket) {
      chain.doFilter(request, response);
      return;
    }
    if ((socket || (api && !read)) && !StudioOriginPolicy.hasExactOrigin(request)) {
      reject(
          request, response, DomainException.forbidden("INVALID_ORIGIN", "Invalid Studio Origin"));
      return;
    }
    if (!login) {
      String token = StudioBrowserSession.token(request);
      var principal = accounts.authenticate(token).orElse(null);
      if (principal == null) {
        reject(
            request, response, DomainException.unauthorized("NOT_AUTHENTICATED", "Login required"));
        return;
      }
      var expected = request.getHeaders("X-Studio-Account");
      boolean matches =
          expected.hasMoreElements()
              ? principal.userId().toString().equals(expected.nextElement())
                  && !expected.hasMoreElements()
              : read || StudioAccountService.isAutomationSession(token);
      if (!matches) {
        reject(
            request, response, DomainException.unauthorized("NOT_AUTHENTICATED", "Login required"));
        return;
      }
      boolean admin =
          under(path, "/api/users")
              || under(path, "/api/admin")
              || (under(path, "/api/platform")
                  && !under(path, "/api/platform/environments")
                  && !under(path, "/api/platform/storage/uploads")
                  && !isPersonalCatalog(path)
                  && !(read
                      && (path.equals("/api/platform/settings/image-input")
                          || path.equals("/api/platform/tools")
                          || path.equals("/api/platform/model-catalog"))));
      if (admin && principal.role() != StudioRole.ADMIN) {
        reject(
            request,
            response,
            DomainException.forbidden("ADMIN_REQUIRED", "Administrator required"));
        return;
      }
      request.setAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, principal);
    }
    chain.doFilter(request, response);
  }

  private static boolean isPersonalCatalog(String path) {
    return under(path, "/api/platform/providers")
        || under(path, "/api/platform/models")
        || under(path, "/api/platform/agents")
        || under(path, "/api/platform/skill-packages")
        || under(path, "/api/platform/mcp-servers");
  }

  private static boolean under(String path, String root) {
    return path.equals(root) || path.startsWith(root + "/");
  }

  private void reject(
      HttpServletRequest request, HttpServletResponse response, DomainException error) {
    problems.resolveException(request, response, null, error);
  }
}
