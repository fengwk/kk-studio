package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class ClusterEnvironmentIdeInternalDataPlaneHandlerTest {
  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID PEER = UUID.fromString("33333333-3333-4333-8333-333333333333");

  @Test
  void ownerAcceptsRequestDispatchesAndCompletesAfterDrainingBody() throws Exception {

    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);

    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    HandlerFixture fixture = new HandlerFixture(dataPlane, registry);

    var stream = fixture.stream(new byte[] {1, 2, 3});
    fixture.handler().handle(PEER, stream);

    verify(fixture.mux).acknowledge(any(byte[].class));
    verify(dataPlane)
        .handleInternalDataPlane(eq(ENV), eq(VIEW), eq("/api/resource?q=1"), any(), any());
    verify(stream).complete();
    DataInputStream response =
        new DataInputStream(new ByteArrayInputStream(fixture.output.toByteArray()));
    assertEquals(200, IdeMuxHttpProtocol.readResponse(response).status());
  }

  @Test
  void rejectsNonOwnerBeforeAcknowledging() throws Exception {
    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(ENV)).thenReturn(Optional.empty());
    HandlerFixture notOwner = new HandlerFixture(mock(IdeGatewayDataPlane.class), registry);
    assertThrows(
        IOException.class, () -> notOwner.handler().handle(PEER, notOwner.stream(new byte[0])));
    verify(notOwner.mux, never()).acknowledge(any(byte[].class));
  }

  @Test
  void callbackFailureReturnsBadGatewayAndStillFinishesRequest() throws Exception {

    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);

    doAnswer(
            invocation -> {
              throw new IOException("callback failed");
            })
        .when(dataPlane)
        .handleInternalDataPlane(any(), any(), any(), any(), any());
    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    HandlerFixture fixture = new HandlerFixture(dataPlane, registry);

    var stream = fixture.stream(new byte[0]);
    fixture.handler().handle(PEER, stream);

    DataInputStream response =
        new DataInputStream(new ByteArrayInputStream(fixture.output.toByteArray()));
    assertEquals(502, IdeMuxHttpProtocol.readResponse(response).status());
    verify(stream).complete();
  }

  @Test
  void committedCallbackFailureLeavesStreamForCancellationWithoutSendingFin() throws Exception {
    IdeGatewayDataPlane dataPlane = mock(IdeGatewayDataPlane.class);
    doAnswer(
            invocation -> {
              HttpServletResponse response = invocation.getArgument(4);
              response.setStatus(201);
              response.getOutputStream().write(42);
              throw new IOException("response interrupted");
            })
        .when(dataPlane)
        .handleInternalDataPlane(any(), any(), any(), any(), any());
    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    HandlerFixture fixture = new HandlerFixture(dataPlane, registry);
    var stream = fixture.stream(new byte[0]);

    assertThrows(IOException.class, () -> fixture.handler().handle(PEER, stream));

    verify(stream, never()).complete();
    verify(fixture.output, never()).close();
    DataInputStream response =
        new DataInputStream(new ByteArrayInputStream(fixture.output.toByteArray()));
    assertEquals(201, IdeMuxHttpProtocol.readResponse(response).status());
    assertEquals(42, response.read());
  }

  private static final class HandlerFixture {
    private final NodeMuxConnections connections = mock(NodeMuxConnections.class);
    private final MuxStream mux = mock(MuxStream.class);
    private final ByteArrayOutputStream output = spy(new ByteArrayOutputStream());
    private final AtomicReference<NodeMuxConnections.Incoming> incoming = new AtomicReference<>();

    private HandlerFixture(IdeGatewayDataPlane provider, EnvironmentOwnerRoutes registry) {
      doAnswer(
              invocation -> {
                incoming.set(invocation.getArgument(1));
                return null;
              })
          .when(connections)
          .register(eq("ide-http"), any(NodeMuxConnections.Incoming.class));
      ClusterEnvironmentIdeInternalDataPlaneController controller =
          new ClusterEnvironmentIdeInternalDataPlaneController(provider, registry, connections);
      controller.registerHandler();
    }

    private NodeMuxConnections.Incoming handler() {
      return incoming.get();
    }

    private NodeMuxConnections.Stream stream(byte[] body) throws IOException {
      IdeMuxHttpProtocol.Request metadata =
          new IdeMuxHttpProtocol.Request(
              ENV, VIEW, "GET", "/api/resource?q=1", "https", "studio.test", 443, null, Map.of());
      when(mux.parameters()).thenReturn(IdeMuxHttpProtocol.encodeRequest(metadata));
      when(mux.input()).thenReturn(new ByteArrayInputStream(body));
      when(mux.output()).thenReturn(output);
      NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
      when(stream.mux()).thenReturn(mux);
      return stream;
    }
  }
}
