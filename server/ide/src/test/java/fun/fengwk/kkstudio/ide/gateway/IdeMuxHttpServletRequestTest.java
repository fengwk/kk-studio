package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeMuxHttpServletRequestTest {
  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @Test
  void relativeWorkerScopeMatchesLocalView() {
    var local = new MockHttpServletRequest();
    String base = IdeDataPaths.viewBase(local, ENV, VIEW);
    local.setRequestURI(base + "nested/sw.js");
    var mux = request("http", "localhost", 80, "/nested/sw.js", null, Map.of(), new byte[0]);
    for (var source : List.of(local, mux)) {
      var response = new MockHttpServletResponse();
      String header = "Service-Worker-Allowed";
      IdeDataHeaderPolicy.applyResponseHeaders(
          200, Map.of(header, List.of("./child/")), source, response, ENV, VIEW);
      assertEquals(base + "nested/child/", response.getHeader(header));
    }
  }

  @Test
  void exposesHttpMetadataHeadersCookiesAndDecodedParameters() {
    IdeMuxHttpServletRequest request =
        request(
            "https",
            "2001:db8::1",
            443,
            "/files?a=one+two&a=three%2Ffour&empty=&flag",
            "https://ide.test",
            Map.of(
                "cOoKiE",
                List.of("other=x; kk_ide_session=session"),
                "X-Test",
                List.of("one", "two")),
            new byte[0]);

    assertEquals("GET", request.getMethod());
    assertEquals("https", request.getScheme());
    assertEquals("2001:db8::1", request.getServerName());
    assertEquals(443, request.getServerPort());
    assertTrue(request.isSecure());
    assertFalse(request.isAsyncStarted());
    assertEquals(0, request.getRemotePort());
    assertEquals(-1, request.getContentLength());
    assertEquals(-1L, request.getContentLengthLong());
    String path = IdeDataPaths.viewBase(request, ENV, VIEW) + "files";
    assertEquals(path, request.getRequestURI());
    assertEquals(path, request.getServletPath());
    assertEquals("", request.getContextPath());
    assertEquals("https://[2001:db8::1]" + path, request.getRequestURL().toString());
    assertEquals("a=one+two&a=three%2Ffour&empty=&flag", request.getQueryString());
    assertEquals("one two", request.getParameter("a"));
    assertArrayEquals(new String[] {"one two", "three/four"}, request.getParameterValues("a"));
    assertEquals("", request.getParameter("empty"));
    assertEquals("", request.getParameter("flag"));
    assertNull(request.getParameter("absent"));
    assertNull(request.getParameterValues("absent"));
    assertFalse(request.getHeaders("Transfer-Encoding").hasMoreElements());
    assertEquals(List.of("one", "two"), enumeration(request.getHeaders("x-test")));
    assertTrue(enumeration(request.getHeaderNames()).contains("Origin"));
    assertEquals("https://ide.test", request.getHeader("origin"));
    assertEquals("session", request.getCookies()[0].getValue());
    assertTrue(request.getParameterMap().containsKey("flag"));
  }

  @Test
  void handlesAbsentQueryCookiesAndServletBodyLifecycle() throws Exception {
    IdeMuxHttpServletRequest request =
        request(
            "http",
            "ide.test",
            8080,
            "/",
            null,
            Map.of("Cookie", List.of("other=value")),
            new byte[] {1, 2, 3});
    assertEquals(
        "http://ide.test:8080" + IdeDataPaths.viewBase(request, ENV, VIEW),
        request.getRequestURL().toString());
    assertFalse(request.isSecure());
    assertNull(request.getQueryString());
    assertTrue(enumeration(request.getParameterNames()).isEmpty());
    assertTrue(request.getParameterMap().isEmpty());
    assertEquals(0, request.getCookies().length);
    assertFalse(request.bodyConsumed());
    request.getInputStream().close();

    var stream = request.getInputStream();
    assertTrue(stream.isReady());
    assertFalse(stream.isFinished());
    assertEquals(1, stream.read());
    assertEquals(2, stream.read(new byte[2], 0, 2));
    assertEquals(-1, stream.read());
    assertTrue(stream.isFinished());
    assertTrue(request.bodyConsumed());
    assertThrows(UnsupportedOperationException.class, () -> stream.setReadListener(null));

    IdeMuxHttpServletRequest undrainable =
        request("http", "ide.test", 80, "/?", null, Map.of(), new byte[] {9, 8});
    assertEquals("", undrainable.getQueryString());
    assertNull(undrainable.getCookies());
    undrainable.drain();
    assertTrue(undrainable.bodyConsumed());
  }

  @Test
  void attributesCanBeEnumeratedRemovedAndCleared() {
    IdeMuxHttpServletRequest request =
        request("http", "ide.test", 80, "/", null, Map.of(), new byte[0]);
    request.setAttribute("trace", "id");
    assertEquals("id", request.getAttribute("trace"));
    assertEquals(List.of("trace"), enumeration(request.getAttributeNames()));
    request.removeAttribute("trace");
    request.setAttribute("nullable", "value");
    request.setAttribute("nullable", null);
    assertNull(request.getAttribute("trace"));
    assertNull(request.getAttribute("nullable"));
  }

  private static IdeMuxHttpServletRequest request(
      String scheme,
      String host,
      int port,
      String path,
      String origin,
      Map<String, List<String>> headers,
      byte[] body) {
    return new IdeMuxHttpServletRequest(
        new IdeMuxHttpProtocol.Request(ENV, VIEW, "GET", path, scheme, host, port, origin, headers),
        new ByteArrayInputStream(body));
  }

  private static <T> List<T> enumeration(Enumeration<T> enumeration) {
    List<T> values = new ArrayList<>();
    enumeration.asIterator().forEachRemaining(values::add);
    return values;
  }
}
