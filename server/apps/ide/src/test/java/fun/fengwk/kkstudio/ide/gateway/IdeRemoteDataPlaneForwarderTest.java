package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class IdeRemoteDataPlaneForwarderTest {
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final ClusterOwnerRoute OWNER = ClusterOwnerRoute.local(UUID.randomUUID());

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
  void forwardDataStreamsBodyAndFiltersResponseHeaders() throws Exception {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    IdeRemoteDataPlaneForwarder forwarder = new IdeRemoteDataPlaneForwarder(connections);
    HttpServletRequest request = request("POST", 443);
    when(request.getContentLengthLong()).thenReturn(4L);
    when(request.getInputStream()).thenReturn(servletInput("body"));
    when(request.getCookies())
        .thenReturn(
            new Cookie[] {new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, "session-token")});
    HttpServletResponse response = mock(HttpServletResponse.class);
    ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
    when(response.getOutputStream()).thenReturn(servletOutput(responseBody));

    ByteArrayOutputStream muxInput = new ByteArrayOutputStream();
    IdeMuxHttpProtocol.writeResponse(
        new DataOutputStream(muxInput),
        201,
        Map.of(
            "X-Allowed", List.of("one", "two"),
            "Connection", List.of("close"),
            "Content-Length", List.of("99"),
            "Set-Cookie", List.of("ignored=yes")));
    muxInput.write("response".getBytes(StandardCharsets.UTF_8));
    MuxStream mux = mock(MuxStream.class);
    when(mux.input()).thenReturn(new ByteArrayInputStream(muxInput.toByteArray()));
    ByteArrayOutputStream uploaded = new ByteArrayOutputStream();
    when(mux.output()).thenReturn(uploaded);
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    when(stream.mux()).thenReturn(mux);
    when(connections.open(
            eq(OWNER.nodeInstanceId()),
            eq("ide-http"),
            eq(1),
            any(byte[].class),
            any(Duration.class)))
        .thenReturn(stream);

    forwarder.forwardDataHttp(request, response, OWNER, ENV, VIEW, "/api/save");

    assertEquals("body", uploaded.toString(StandardCharsets.UTF_8));
    assertEquals("response", responseBody.toString(StandardCharsets.UTF_8));
    verify(response).setStatus(201);
    verify(response).addHeader("X-Allowed", "one");
    verify(response).addHeader("X-Allowed", "two");
    verify(response, never()).addHeader(eq("Connection"), anyString());
    verify(response, never()).addHeader(eq("Set-Cookie"), anyString());
    verify(stream).complete();
    ArgumentCaptor<byte[]> metadata = ArgumentCaptor.forClass(byte[].class);
    verify(connections)
        .open(
            eq(OWNER.nodeInstanceId()),
            eq("ide-http"),
            eq(1),
            metadata.capture(),
            any(Duration.class));
    assertEquals(
        List.of(IdeGatewayConstants.SESSION_COOKIE_NAME + "=session-token"),
        IdeMuxHttpProtocol.decodeRequest(metadata.getValue()).headers().get("Cookie"));
  }

  @Test
  void managementForwardingPreservesSetCookieAndRejectsInvalidBoundaryInputs() throws Exception {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    IdeRemoteDataPlaneForwarder forwarder = new IdeRemoteDataPlaneForwarder(connections);
    HttpServletResponse response = mock(HttpServletResponse.class);
    ByteArrayOutputStream wire = new ByteArrayOutputStream();
    IdeMuxHttpProtocol.writeResponse(
        new DataOutputStream(wire), 200, Map.of("Set-Cookie", List.of("session=renewed")));
    MuxStream mux = mock(MuxStream.class);
    when(mux.input()).thenReturn(new ByteArrayInputStream(wire.toByteArray()));
    when(mux.output()).thenReturn(new ByteArrayOutputStream());
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    when(stream.mux()).thenReturn(mux);
    when(connections.open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class)))
        .thenReturn(stream);
    when(response.getOutputStream()).thenReturn(servletOutput(new ByteArrayOutputStream()));

    forwarder.forwardManagementHttp(
        request("GET", 443),
        response,
        OWNER,
        ENV,
        VIEW,
        IdeGatewayConstants.SESSION_ENDPOINT + "?x=1");

    verify(response).addHeader("Set-Cookie", "session=renewed");
    HttpServletResponse invalidResponse = mock(HttpServletResponse.class);
    forwarder.forwardDataHttp(
        request("GET", 443), invalidResponse, OWNER, ENV, VIEW, "//outside.example/");
    verify(invalidResponse).sendError(HttpServletResponse.SC_BAD_REQUEST);
    verify(connections, times(1))
        .open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class));
  }

  @Test
  void mapsRequestUploadFailureToServiceUnavailableAndClosesStream() throws Exception {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    HttpServletRequest request = request("POST", 443);
    when(request.getContentLengthLong()).thenReturn(1L);
    when(request.getInputStream())
        .thenReturn(
            new ServletInputStream() {
              @Override
              public int read() throws IOException {
                throw new IOException("request body failed");
              }

              @Override
              public boolean isFinished() {
                return false;
              }

              @Override
              public boolean isReady() {
                return true;
              }

              @Override
              public void setReadListener(ReadListener listener) {}
            });
    ByteArrayOutputStream wire = new ByteArrayOutputStream();
    IdeMuxHttpProtocol.writeResponse(new DataOutputStream(wire), 200, Map.of());
    MuxStream mux = mock(MuxStream.class);
    when(mux.input()).thenReturn(new ByteArrayInputStream(wire.toByteArray()));
    when(mux.output()).thenReturn(new ByteArrayOutputStream());
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    when(stream.mux()).thenReturn(mux);
    when(connections.open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class)))
        .thenReturn(stream);
    HttpServletResponse response = mock(HttpServletResponse.class);
    when(response.getOutputStream()).thenReturn(servletOutput(new ByteArrayOutputStream()));

    new IdeRemoteDataPlaneForwarder(connections)
        .forwardDataHttp(request, response, OWNER, ENV, VIEW, "/upload");

    verify(stream, atLeastOnce()).close();
    verify(response).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void mapsMuxOpenFailureToServiceUnavailable() throws Exception {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    when(connections.open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class)))
        .thenThrow(new IOException("owner unavailable"));
    HttpServletResponse response = mock(HttpServletResponse.class);

    new IdeRemoteDataPlaneForwarder(connections)
        .forwardDataHttp(request("GET", 443), response, OWNER, ENV, VIEW, "/");

    verify(response).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void rejectsInvalidAuthorityAndMultipleOriginsWithoutOpeningMux() throws Exception {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    IdeRemoteDataPlaneForwarder forwarder = new IdeRemoteDataPlaneForwarder(connections);
    HttpServletResponse badAuthority = mock(HttpServletResponse.class);
    forwarder.forwardDataHttp(request("GET", 0), badAuthority, OWNER, ENV, VIEW, "/");
    verify(badAuthority).sendError(HttpServletResponse.SC_BAD_REQUEST);

    HttpServletRequest multipleOrigins = request("GET", 443);
    when(multipleOrigins.getHeaders("Origin"))
        .thenReturn(Collections.enumeration(List.of("https://one.test", "https://two.test")));
    HttpServletResponse forbidden = mock(HttpServletResponse.class);
    forwarder.forwardDataHttp(multipleOrigins, forbidden, OWNER, ENV, VIEW, "/");
    verify(forbidden).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(connections, never())
        .open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class));
  }

  private static HttpServletRequest request(String method, int port) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getMethod()).thenReturn(method);
    when(request.getScheme()).thenReturn("https");
    when(request.getServerName()).thenReturn("studio.example.test");
    when(request.getServerPort()).thenReturn(port);
    when(request.getContentLengthLong()).thenReturn(-1L);
    when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(request.getHeaders(anyString())).thenReturn(Collections.emptyEnumeration());
    return request;
  }

  private static ServletInputStream servletInput(String value) {
    ByteArrayInputStream input = new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    return new ServletInputStream() {
      @Override
      public int read() {
        return input.read();
      }

      @Override
      public boolean isFinished() {
        return input.available() == 0;
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener listener) {}
    };
  }

  private static ServletOutputStream servletOutput(OutputStream output) {
    return new ServletOutputStream() {
      @Override
      public void write(int value) throws IOException {
        output.write(value);
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setWriteListener(WriteListener listener) {}
    };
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
