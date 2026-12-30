package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeForwardedRequestTest {
  @Test
  void syntheticRequestRestoresOriginHeadersQueryAndBodyWithoutPrincipal() throws Exception {
    IdeMuxHttpProtocol.Request metadata =
        new IdeMuxHttpProtocol.Request(
            EnvironmentId.parse("9007199254740993"),
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            "POST",
            "/src/app.ts?workspace=%2Froot&flag=1&flag=2",
            "https",
            "studio.example.test",
            443,
            "https://studio.example.test",
            Map.of("X-App", List.of("value"), "Cookie", List.of("kk_ide_session=token")));
    IdeMuxHttpServletRequest request =
        new IdeMuxHttpServletRequest(metadata, new ByteArrayInputStream("payload".getBytes()));

    assertEquals("POST", request.getMethod());
    assertEquals("https", request.getScheme());
    assertEquals("studio.example.test", request.getServerName());
    assertEquals(443, request.getServerPort());
    String publicPath = "/ide/9007199254740993/22222222-2222-4222-8222-222222222222/src/app.ts";
    assertEquals(publicPath, request.getRequestURI());
    assertEquals("https://studio.example.test" + publicPath, request.getRequestURL().toString());
    assertEquals("/src/app.ts?workspace=%2Froot&flag=1&flag=2", metadata.pathAndQuery());
    assertEquals("workspace=%2Froot&flag=1&flag=2", request.getQueryString());
    assertEquals("/root", request.getParameter("workspace"));
    assertArrayEquals(new String[] {"1", "2"}, request.getParameterValues("flag"));
    assertEquals("https://studio.example.test", request.getHeader("Origin"));
    assertEquals("value", request.getHeader("x-app"));
    assertEquals("kk_ide_session=token", request.getHeader("Cookie"));
    assertEquals("payload", new String(request.getInputStream().readAllBytes()));
    assertTrue(request.isSecure());
    assertNull(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE));
  }
}
