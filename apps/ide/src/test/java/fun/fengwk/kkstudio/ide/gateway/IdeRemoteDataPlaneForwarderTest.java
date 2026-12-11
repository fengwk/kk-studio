package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeRemoteDataPlaneForwarderTest {
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");

  @Test
  void requestMetadataRoundTripsTypedOwnerLocalHttpFields() throws Exception {
    IdeMuxHttpProtocol.Request original =
        new IdeMuxHttpProtocol.Request(
            ENV,
            VIEW,
            "POST",
            "/api/save?file=a%2Fb",
            "https",
            "ide.example.test",
            443,
            "https://studio.example.test",
            Map.of(
                "Content-Type", List.of("application/json"),
                "Cookie", List.of("kk_ide_session=ide-session")));

    IdeMuxHttpProtocol.Request decoded =
        IdeMuxHttpProtocol.decodeRequest(IdeMuxHttpProtocol.encodeRequest(original));

    assertEquals(original, decoded);
  }

  @Test
  void requestMetadataRejectsUnsafePathsAndOversizedHeaders() throws Exception {
    IdeMuxHttpProtocol.Request unsafe =
        new IdeMuxHttpProtocol.Request(
            ENV, VIEW, "GET", "//outside.example/", "https", "studio.example", 443, null, Map.of());
    assertThrows(
        IOException.class,
        () -> IdeMuxHttpProtocol.decodeRequest(IdeMuxHttpProtocol.encodeRequest(unsafe)));

    IdeMuxHttpProtocol.Request oversized =
        new IdeMuxHttpProtocol.Request(
            ENV,
            VIEW,
            "GET",
            "/",
            "https",
            "studio.example",
            443,
            null,
            Map.of("X-Large", List.of("x".repeat(IdeMuxHttpProtocol.MAX_METADATA_BYTES))));
    assertThrows(IOException.class, () -> IdeMuxHttpProtocol.encodeRequest(oversized));

    IdeMuxHttpProtocol.Request loginCookie =
        new IdeMuxHttpProtocol.Request(
            ENV,
            VIEW,
            "GET",
            "/",
            "https",
            "studio.example",
            443,
            null,
            Map.of("Cookie", List.of("studio_login=credential")));
    assertThrows(IOException.class, () -> IdeMuxHttpProtocol.encodeRequest(loginCookie));
  }

  @Test
  void responseMetadataHasExplicitBoundedLengthPrefix() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    IdeMuxHttpProtocol.writeResponse(
        new DataOutputStream(bytes), 206, Map.of("Content-Type", List.of("text/plain")));

    IdeMuxHttpProtocol.Response decoded =
        IdeMuxHttpProtocol.readResponse(
            new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));

    assertEquals(206, decoded.status());
    assertEquals(List.of("text/plain"), decoded.headers().get("Content-Type"));
    assertThrows(
        IOException.class,
        () ->
            IdeMuxHttpProtocol.readResponse(
                new DataInputStream(new ByteArrayInputStream(new byte[] {0, 0, 0, 0}))));
  }

  @Test
  void syntheticServletResponseWritesTypedHeadersAndStreamsWriterBody() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    IdeMuxHttpServletResponse response = new IdeMuxHttpServletResponse(new DataOutputStream(bytes));
    response.setStatus(201);
    response.setContentType("application/json; charset=UTF-8");
    response.getWriter().write("json-body");
    response.finish();

    DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    IdeMuxHttpProtocol.Response metadata = IdeMuxHttpProtocol.readResponse(input);
    assertEquals(201, metadata.status());
    assertEquals(
        List.of("application/json; charset=UTF-8"), metadata.headers().get("Content-Type"));
    assertEquals("json-body", new String(input.readAllBytes(), StandardCharsets.UTF_8));
  }
}
