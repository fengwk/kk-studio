package fun.fengwk.kkstudio.ide.http;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayDataPlane;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayFilter;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;

import java.util.UUID;

class IdeGatewayFilterTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @Test
  void routesViewScopedTrafficToDataPlane() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);

    HttpServletRequest req = request("/ide/" + ENV + "/" + VIEW + "/src/main.ts", "a=1");
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(dataPlane)
        .handleBrowserTraffic(eq(ENV), eq(VIEW), eq("/src/main.ts?a=1"), same(req), same(res));
    verifyNoInteractions(chain);
  }

  @Test
  void nonIdeRoutesPassThroughChain() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);

    HttpServletRequest req = request("/api/v1/projects", null);
    when(req.getServerName()).thenReturn("studio.example.com");
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(chain).doFilter(req, res);
    verifyNoInteractions(dataPlane);
  }

  @Test
  void rejectsIdeRoutesOnStudioOrigin() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    HttpServletRequest req = request("/ide/" + ENV + "/" + VIEW + "/index.html", null);
    when(req.getServerName()).thenReturn("studio.example.com");
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void ideOriginRejectsStudioAndUnbuiltStaticPaths() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    HttpServletResponse response = mock(HttpServletResponse.class);

    filter.doFilter(request("/workspace", null), response, chain);
    HttpServletRequest missing = request("/ide-static/4.123.0/missing.js", null);
    when(missing.getMethod()).thenReturn("GET");
    filter.doFilter(missing, response, chain);

    verify(response, times(2)).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void rejectsWebSocketUpgradeInsteadOfActivatingAnIdeWebSocketGateway() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    HttpServletRequest req = request("/ide/" + ENV + "/" + VIEW + "/socket", null);
    when(req.getHeader("Upgrade")).thenReturn("websocket");
    when(req.getHeader("Connection")).thenReturn("Upgrade");
    HttpServletResponse response = mock(HttpServletResponse.class);

    filter.doFilter(req, response, chain);

    verify(response).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void redirectsMissingTrailingSlashOnView() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);

    HttpServletRequest req = request("/ide/" + ENV + "/" + VIEW, null);
    when(req.getContextPath()).thenReturn("");
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
    verify(res).setHeader("Location", "/ide/" + ENV + "/" + VIEW + "/");
    verifyNoInteractions(dataPlane);
  }

  @Test
  void redirectsWithinContextPathAndPreservesRawQuery() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    String base = "/studio/ide/" + ENV + "/" + VIEW;
    // 验证重定向不解码、不重排重复的查询参数。
    String query = "path=%2Fsrc%2Fmain.ts&path=a+b";
    HttpServletRequest req = request(base, query);
    when(req.getContextPath()).thenReturn("/studio");
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
    verify(res).setHeader("Location", base + "/?" + query);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void rejectsNonCanonicalViewPathWithoutDispatching() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    // 大写 UUID 可被解析，但不能作为 canonical 路由标识进入数据面。
    HttpServletRequest req =
        request("/ide/" + ENV + "/AAAAAAAA-2222-4222-8222-222222222222/src/main.ts", null);
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void rejectsMalformedEnvironmentPathWithoutDispatching() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    // /ide/ 下的无效环境地址应返回 404，而不是当作普通业务路径放行。
    HttpServletRequest req = request("/ide/not-an-environment/" + VIEW + "/src/main.ts", null);
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);
  }

  @Test
  void environmentRootWithoutViewIsNotFound() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);

    HttpServletRequest req = request("/ide/" + ENV, null);
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane);
  }

  @Test
  void environmentRootWithTrailingSlashIsNotFound() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);

    HttpServletRequest req = request("/ide/" + ENV + "/", null);
    HttpServletResponse res = mock(HttpServletResponse.class);

    filter.doFilter(req, res, chain);

    verify(res).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane);
  }

  private static HttpServletRequest request(String uri, String query) {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getRequestURI()).thenReturn(uri);
    when(req.getQueryString()).thenReturn(query);
    when(req.getScheme()).thenReturn("https");
    when(req.getServerName()).thenReturn("ide.example.com");
    when(req.getServerPort()).thenReturn(443);
    return req;
  }

  private static IdeGatewayFilter filter(IdeGatewayDataPlane dataPlane) {
    return new IdeGatewayFilter(dataPlane, new IdeGatewayOrigins("https://ide.example.com"));
  }
}
