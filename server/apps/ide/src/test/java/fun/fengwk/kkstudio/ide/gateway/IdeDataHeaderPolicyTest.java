package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeDataHeaderPolicyTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @Test
  void forwardRequestHeadersFiltersCredentialsAndHopByHop() {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getHeaderNames())
        .thenAnswer(
            inv ->
                Collections.enumeration(
                    List.of(
                        "Cookie",
                        "Authorization",
                        "Host",
                        "Content-Length",
                        "Connection",
                        "Upgrade",
                        "X-Forwarded-For",
                        "X-KK-Cluster-Signature",
                        "X-Custom-Safe",
                        "Sec-WebSocket-Key")));
    when(req.getHeaders("Cookie")).thenAnswer(inv -> Collections.enumeration(List.of("session=1")));
    when(req.getHeaders("Authorization"))
        .thenAnswer(inv -> Collections.enumeration(List.of("Bearer abc")));
    when(req.getHeaders("X-Custom-Safe"))
        .thenAnswer(inv -> Collections.enumeration(List.of("safe-value")));
    when(req.getHeaders("Sec-WebSocket-Key"))
        .thenAnswer(inv -> Collections.enumeration(List.of("key123")));
    when(req.getHeaders("Connection")).thenAnswer(inv -> Collections.enumeration(List.of("Close")));

    Map<String, List<String>> httpHeaders = IdeDataHeaderPolicy.forwardRequestHeaders(req);
    assertFalse(httpHeaders.containsKey("Cookie"));
    assertFalse(httpHeaders.containsKey("Authorization"));
    assertFalse(httpHeaders.containsKey("Host"));
    assertFalse(httpHeaders.containsKey("X-Forwarded-For"));
    assertFalse(httpHeaders.containsKey("X-KK-Cluster-Signature"));
    assertFalse(httpHeaders.containsKey("Sec-WebSocket-Key"));
    assertEquals(List.of("safe-value"), httpHeaders.get("X-Custom-Safe"));
  }

  @Test
  void isForwardableResponseHeaderFiltersSetCookieAndHopByHopCaseInsensitively() {
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("set-cookie"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Set-Cookie"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("SET-COOKIE"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("content-length"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Content-Length"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("connection"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Connection"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Keep-Alive"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Transfer-Encoding"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("upgrade"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Upgrade"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("sec-websocket-protocol"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Sec-WebSocket-Protocol"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("sec-websocket-extensions"));
    assertTrue(IdeDataHeaderPolicy.isForwardableResponseHeader("content-type"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader(null));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("Bad Header"));
  }

  @Test
  void applyResponseHeadersRebasesLocationAndWorkerScope() {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getContextPath()).thenReturn("");
    HttpServletResponse res = mock(HttpServletResponse.class);

    Map<String, List<String>> headers =
        Map.of(
            "Location", List.of("/dashboard"),
            "Service-Worker-Allowed", List.of("/"),
            "Content-Type", List.of("text/html"),
            "Set-Cookie", List.of("forbidden=true"));

    IdeDataHeaderPolicy.applyResponseHeaders(200, headers, req, res, ENV, VIEW);

    verify(res).setStatus(200);
    verify(res).addHeader("Location", "/ide/" + ENV + "/" + VIEW + "/dashboard");
    verify(res).addHeader("Service-Worker-Allowed", "/ide/" + ENV + "/" + VIEW + "/");
    verify(res).addHeader("Content-Type", "text/html");
  }

  @Test
  void sendErrorResetsWhenNotCommitted() throws IOException {
    HttpServletResponse res = mock(HttpServletResponse.class);
    when(res.isCommitted()).thenReturn(false);
    IdeDataHeaderPolicy.sendError(res, 404);
    verify(res).reset();
    verify(res).sendError(404);
  }

  @Test
  void hopByHopIncludesProxyConnection() {
    assertTrue(IdeDataHeaderPolicy.isHopByHop("proxy-connection"));
    assertTrue(IdeDataHeaderPolicy.isHopByHop("Proxy-Connection"));
    assertFalse(IdeDataHeaderPolicy.isForwardableResponseHeader("proxy-connection"));
  }

  @Test
  void headerValidationAndMalformedDiscard() {
    assertTrue(IdeDataHeaderPolicy.isValidHeaderName("Content-Type"));
    assertTrue(IdeDataHeaderPolicy.isValidHeaderName("X-Custom_Header.1"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderName(""));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderName("Header:Colon"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderName("Header Space"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderName("Header\nBreak"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderName(null));

    assertTrue(IdeDataHeaderPolicy.isValidHeaderValue("plain text"));
    assertTrue(IdeDataHeaderPolicy.isValidHeaderValue("value\twith\ttab"));
    assertFalse(IdeDataHeaderValueTest("value\r\nCRLF"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderValue(null));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderValue("bad\0null"));
    assertFalse(IdeDataHeaderPolicy.isValidHeaderValue("bad\u0007bell"));

    // forwardRequestHeaders discards malformed names and values
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getHeaderNames())
        .thenReturn(Collections.enumeration(List.of("Bad:Name", "Valid-Name", "Bad-Val-Name")));
    when(req.getHeaders("Valid-Name")).thenReturn(Collections.enumeration(List.of("good-val")));
    when(req.getHeaders("Bad-Val-Name")).thenReturn(Collections.enumeration(List.of("bad\r\nval")));
    Map<String, List<String>> forwarded = IdeDataHeaderPolicy.forwardRequestHeaders(req);
    assertFalse(forwarded.containsKey("Bad:Name"));
    assertFalse(forwarded.containsKey("Bad-Val-Name"));
    assertEquals(List.of("good-val"), forwarded.get("Valid-Name"));

    // applyResponseHeaders discards malformed names and values
    HttpServletRequest respReq = mock(HttpServletRequest.class);
    HttpServletResponse resp = mock(HttpServletResponse.class);
    Map<String, List<String>> respHeaders =
        Map.of(
            "Bad:Resp", List.of("v"),
            "Good-Resp", List.of("bad\nval", "good-val"));
    IdeDataHeaderPolicy.applyResponseHeaders(200, respHeaders, respReq, resp, ENV, VIEW);
    verify(resp).addHeader("Good-Resp", "good-val");
  }

  private static boolean IdeDataHeaderValueTest(String val) {
    return IdeDataHeaderPolicy.isValidHeaderValue(val);
  }
}
