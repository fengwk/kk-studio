package fun.fengwk.kkstudio.platform.harness.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadUnavailableException;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

/** Verifies typed payload RPC routing, deadlines, and domain error mapping. */
class ClusterRealtimePayloadClientTest {

  private static final UUID OWNER = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID THREAD = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID PAYLOAD = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final String EVENT_JSON =
      "{\"threadId\":\"11111111-1111-1111-1111-111111111111\",\"text\":\"界面\"}";

  @Test
  void callsOwnerWithTypedPayloadAndShortDeadline() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    when(rpc.call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            ClusterRealtimePayloadClient.DEFAULT_REQUEST_TIMEOUT))
        .thenReturn(new RealtimePayloadRpc.Response(EVENT_JSON));
    ClusterRealtimePayloadClient client = new ClusterRealtimePayloadClient(rpc);

    assertEquals(EVENT_JSON, client.fetch(OWNER, THREAD, PAYLOAD));
    verify(rpc)
        .call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            Duration.ofSeconds(2));
  }

  @Test
  void missingPayloadFailureMapsToUnavailable() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    when(rpc.call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            ClusterRealtimePayloadClient.DEFAULT_REQUEST_TIMEOUT))
        .thenThrow(new NodeRpc.Failure("not_found", "missing"));

    RealtimePayloadUnavailableException error =
        assertThrows(
            RealtimePayloadUnavailableException.class,
            () -> new ClusterRealtimePayloadClient(rpc).fetch(OWNER, THREAD, PAYLOAD));
    assertEquals("realtime payload was not found", error.getMessage());
  }

  @Test
  void ioFailureMapsToUnavailableWithoutRetry() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    when(rpc.call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            ClusterRealtimePayloadClient.DEFAULT_REQUEST_TIMEOUT))
        .thenThrow(new IOException("rpc transport failed"));

    assertThrows(
        RealtimePayloadUnavailableException.class,
        () -> new ClusterRealtimePayloadClient(rpc).fetch(OWNER, THREAD, PAYLOAD));
    verify(rpc)
        .call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            ClusterRealtimePayloadClient.DEFAULT_REQUEST_TIMEOUT);
  }

  @Test
  void otherRpcFailuresAndMalformedOversizeResponseAreUnavailable() throws Exception {
    NodeRpc rpc = mock(NodeRpc.class);
    when(rpc.call(
            OWNER,
            RealtimePayloadRpc.FETCH,
            new RealtimePayloadRpc.Request(PAYLOAD),
            ClusterRealtimePayloadClient.DEFAULT_REQUEST_TIMEOUT))
        .thenThrow(new NodeRpc.Failure("forbidden", "denied"));

    assertThrows(
        RealtimePayloadUnavailableException.class,
        () -> new ClusterRealtimePayloadClient(rpc).fetch(OWNER, THREAD, PAYLOAD));
    assertThrows(
        IllegalArgumentException.class,
        () -> new RealtimePayloadRpc.Response("x".repeat(2 * 1024 * 1024 + 1)));
  }
}
