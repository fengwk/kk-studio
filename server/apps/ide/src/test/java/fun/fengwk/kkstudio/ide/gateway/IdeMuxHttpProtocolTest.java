package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeMuxHttpProtocolTest {
  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @Test
  void responseRequiresAtLeastOneValuePerHeader() throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    assertThrows(
        IOException.class,
        () -> IdeMuxHttpProtocol.writeResponse(out, 200, Map.of("X-Test", List.of())));
    assertEquals(0, bytes.size());
    for (var headers : List.of(Map.<String, List<String>>of(), Map.of("X-Test", List.of("one")))) {
      IdeMuxHttpProtocol.writeResponse(out, 200, headers);
      assertEquals(headers, readResponse(bytes.toByteArray()).headers());
      bytes.reset();
    }
  }

  @Test
  void rejectsInvalidRequestFieldsAndUnsafeHeaders() {
    assertInvalid(request(null, "GET", "/", "https", "ide.test", 443, null, Map.of()));
    assertInvalid(request(ENV, "get", "/", "https", "ide.test", 443, null, Map.of()));
    assertInvalid(request(ENV, "GET", "//outside.test/", "https", "ide.test", 443, null, Map.of()));
    assertInvalid(request(ENV, "GET", "/#fragment", "https", "ide.test", 443, null, Map.of()));
    assertInvalid(request(ENV, "GET", "/", "ftp", "ide.test", 443, null, Map.of()));
    assertInvalid(request(ENV, "GET", "/", "https", "ide.test", 0, null, Map.of()));
    assertInvalid(request(ENV, "GET", "/", "https", "ide.test", 443, "bad\rvalue", Map.of()));
    assertInvalid(
        request(
            ENV,
            "GET",
            "/",
            "https",
            "ide.test",
            443,
            null,
            Map.of("Host", List.of("other.test"))));
    assertInvalid(
        request(
            ENV,
            "GET",
            "/",
            "https",
            "ide.test",
            443,
            null,
            Map.of("X-Forwarded-For", List.of("127.0.0.1"))));
    assertInvalid(
        request(
            ENV,
            "GET",
            "/",
            "https",
            "ide.test",
            443,
            null,
            Map.of("Cookie", List.of("kk_ide_session=a; other=b"))));
    assertInvalid(
        request(
            ENV,
            "GET",
            "/",
            "https",
            "ide.test",
            443,
            null,
            Map.of("X-Test", List.of("bad\nvalue"))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"X-Kk-Studio-Test", "X-Kk-Origin-Test"})
  void reservedRequestHeadersAreFilteredAtIngressAndRejectedByMux(String name) throws IOException {
    var servletRequest = new MockHttpServletRequest();
    servletRequest.addHeader(name, "ignored");
    servletRequest.addHeader("X-App_Tag!", "value\twith tab");

    var forwarded = IdeDataHeaderPolicy.forwardRequestHeaders(servletRequest);
    assertEquals(Map.of("X-App_Tag!", List.of("value\twith tab")), forwarded);
    assertInvalid(
        request(ENV, "GET", "/", "https", "ide.test", 443, null, Map.of(name, List.of("ignored"))));

    var metadata = request(ENV, "GET", "/", "https", "ide.test", 443, null, forwarded);
    assertEquals(
        metadata, IdeMuxHttpProtocol.decodeRequest(IdeMuxHttpProtocol.encodeRequest(metadata)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "with space", "with,comma", "非ASCII"})
  void invalidCookieValuesAreNotAcceptedAtEitherBoundary(String value) {
    var servletRequest = new MockHttpServletRequest();
    servletRequest.setCookies(new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, value));
    assertNull(IdeBrowserSessionRegistry.sessionCookie(servletRequest));
    assertInvalid(
        request(
            ENV,
            "GET",
            "/",
            "https",
            "ide.test",
            443,
            null,
            Map.of("Cookie", List.of(IdeGatewayConstants.SESSION_COOKIE_NAME + "=" + value))));
  }

  @Test
  void rejectsMalformedWireVersionLengthStatusHeadersAndTrailingBytes() throws Exception {
    byte[] encoded =
        IdeMuxHttpProtocol.encodeRequest(
            request(ENV, "GET", "/", "https", "ide.test", 443, null, Map.of()));
    encoded[0] = 1;
    assertThrows(IOException.class, () -> IdeMuxHttpProtocol.decodeRequest(encoded));
    assertThrows(IOException.class, () -> IdeMuxHttpProtocol.decodeRequest(new byte[] {2, 0}));

    assertThrows(IOException.class, () -> readResponse(new byte[] {0, 0, 0, 4}));
    assertThrows(IOException.class, () -> readResponse(new byte[] {0, 0, 0, 5, 2}));
    assertThrows(IOException.class, () -> readResponse(metadata(2, 99, 0, new byte[0])));
    assertThrows(IOException.class, () -> readResponse(metadata(2, 200, 0, new byte[] {0})));
    assertThrows(IOException.class, () -> readResponse(metadata(2, 200, 0, new byte[0], (byte) 7)));
  }

  @Test
  void rejectsHeaderLimitsAndFieldBounds() {
    Map<String, List<String>> tooMany = new LinkedHashMap<>();
    for (int i = 0; i < 65; i++) {
      tooMany.put("X-" + i, List.of("v"));
    }
    assertThrows(
        IOException.class,
        () ->
            IdeMuxHttpProtocol.writeResponse(
                new DataOutputStream(new ByteArrayOutputStream()), 200, tooMany));
    assertThrows(
        IOException.class,
        () ->
            IdeMuxHttpProtocol.writeResponse(
                new DataOutputStream(new ByteArrayOutputStream()),
                200,
                Map.of("X-Test", Collections.nCopies(17, "v"))));
    assertThrows(
        IOException.class,
        () ->
            IdeMuxHttpProtocol.writeResponse(
                new DataOutputStream(new ByteArrayOutputStream()),
                200,
                Map.of("X-Test", List.of("x".repeat(4097)))));
  }

  private static IdeMuxHttpProtocol.Request request(
      EnvironmentId env,
      String method,
      String path,
      String scheme,
      String host,
      int port,
      String origin,
      Map<String, List<String>> headers) {
    return new IdeMuxHttpProtocol.Request(
        env, VIEW, method, path, scheme, host, port, origin, headers);
  }

  private static void assertInvalid(IdeMuxHttpProtocol.Request request) {
    assertThrows(IOException.class, () -> IdeMuxHttpProtocol.encodeRequest(request));
  }

  private static IdeMuxHttpProtocol.Response readResponse(byte[] payload) throws IOException {
    return IdeMuxHttpProtocol.readResponse(new DataInputStream(new ByteArrayInputStream(payload)));
  }

  private static byte[] metadata(
      int version, int status, int headerCount, byte[] trailing, byte... extra) throws IOException {
    ByteArrayOutputStream encoded = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(encoded)) {
      out.writeInt(7 + trailing.length + extra.length);
      out.writeByte(version);
      out.writeInt(status);
      out.writeShort(headerCount);
      out.write(trailing);
      out.write(extra);
    }
    return encoded.toByteArray();
  }
}
