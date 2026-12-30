package fun.fengwk.kkstudio.ide.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayDataPlane;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayFilter;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;

import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

class IdeGatewayFilterTest {

  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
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

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not-an-environment",
        "11111111-1111-1111-1111-111111111111",
        "0",
        "01",
        "+1",
        "9223372036854775808"
      })
  void rejectsMalformedEnvironmentPathWithoutDispatching(String environmentId) throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    // /ide/ 下的无效环境地址应返回 404，而不是当作普通业务路径放行。
    HttpServletRequest req = request("/ide/" + environmentId + "/" + VIEW + "/src/main.ts", null);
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

  @Test
  void rejectsInvalidIdeRoutesAndIgnoresIdeErrorDispatch() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    HttpServletResponse response = mock(HttpServletResponse.class);

    filter.doFilter(
        request("/ide/not-an-environment/" + VIEW + "/src/main.ts", null), response, chain);

    verify(response).sendError(HttpServletResponse.SC_NOT_FOUND);
    verifyNoInteractions(dataPlane, chain);

    HttpServletRequest error = request("/workspace", null);
    when(error.getDispatcherType()).thenReturn(DispatcherType.ERROR);
    filter.doFilter(error, response, chain);
  }

  @Test
  void servesPackagedStaticAssetsAndEnforcesMethodAndPath(@TempDir Path resources)
      throws Exception {
    String version = "test-version";
    Path asset = resources.resolve("ide-static").resolve(version).resolve("lib/vscode/out/app.js");
    Files.createDirectories(asset.getParent());
    Files.writeString(asset, "asset-body");
    ClassLoader previous = Thread.currentThread().getContextClassLoader();
    try (URLClassLoader loader = new URLClassLoader(new URL[] {resources.toUri().toURL()}, null)) {
      Thread.currentThread().setContextClassLoader(loader);
      IdeGatewayOrigins origins = mock(IdeGatewayOrigins.class);
      when(origins.configuredOrigin()).thenReturn("https://ide.example.com");
      when(origins.staticBase()).thenReturn("/ide-static/" + version);
      IdeGatewayFilter filter = new IdeGatewayFilter(mock(IdeGatewayDataPlane.class), origins);
      FilterChain chain = mock(FilterChain.class);
      String assetPath = "/ide-static/" + version + "/lib/vscode/out/app.js";
      HttpServletResponse getResponse = mock(HttpServletResponse.class);
      ServletContext servletContext = mock(ServletContext.class);
      when(servletContext.getMimeType("out/app.js")).thenReturn("text/javascript");
      HttpServletRequest getRequest = request(assetPath, null);
      when(getRequest.getMethod()).thenReturn("GET");
      when(getRequest.getServletContext()).thenReturn(servletContext);
      ByteArrayOutputStream body = new ByteArrayOutputStream();
      ServletOutputStream output =
          new ServletOutputStream() {
            @Override
            public boolean isReady() {
              return true;
            }

            @Override
            public void setWriteListener(WriteListener listener) {}

            @Override
            public void write(int value) {
              body.write(value);
            }
          };
      when(getResponse.getOutputStream()).thenReturn(output);

      filter.doFilter(getRequest, getResponse, chain);

      assertEquals("asset-body", body.toString());
      verify(getResponse).setContentType("text/javascript");
      verify(getResponse).setContentLengthLong(10);

      HttpServletRequest post = request(assetPath, null);
      when(post.getMethod()).thenReturn("POST");
      HttpServletResponse postResponse = mock(HttpServletResponse.class);
      filter.doFilter(post, postResponse, chain);
      verify(postResponse).setHeader("Allow", "GET, HEAD");
      verify(postResponse).sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);

      HttpServletResponse invalidResponse = mock(HttpServletResponse.class);
      HttpServletRequest invalid =
          request("/ide-static/" + version + "/lib/vscode/out/../secret.js", null);
      when(invalid.getMethod()).thenReturn("GET");
      filter.doFilter(invalid, invalidResponse, chain);
      verify(invalidResponse).sendError(HttpServletResponse.SC_NOT_FOUND);

      HttpServletResponse missingResponse = mock(HttpServletResponse.class);
      HttpServletRequest missing =
          request("/ide-static/" + version + "/lib/vscode/out/missing.js", null);
      when(missing.getMethod()).thenReturn("GET");
      filter.doFilter(missing, missingResponse, chain);
      verify(missingResponse).sendError(HttpServletResponse.SC_NOT_FOUND);

      HttpServletResponse malformedResponse = mock(HttpServletResponse.class);
      HttpServletRequest malformed =
          request("/ide-static/" + version + "/lib/vscode/out/a%20b.js", null);
      when(malformed.getMethod()).thenReturn("GET");
      filter.doFilter(malformed, malformedResponse, chain);
      verify(malformedResponse).sendError(HttpServletResponse.SC_NOT_FOUND);
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void allowsOtherHostDuringErrorDispatch() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    IdeGatewayFilter filter = filter(dataPlane);
    FilterChain chain = mock(FilterChain.class);
    HttpServletRequest request = request("/workspace", null);
    when(request.getDispatcherType()).thenReturn(DispatcherType.ERROR);
    when(request.getServerName()).thenReturn("studio.example.com");
    HttpServletResponse response = mock(HttpServletResponse.class);

    filter.doFilter(request, response, chain);

    verify(chain).doFilter(request, response);
    verifyNoInteractions(dataPlane, response);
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
