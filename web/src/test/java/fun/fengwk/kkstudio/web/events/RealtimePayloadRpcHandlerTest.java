package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadBuffer;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadRpc;

import java.io.IOException;
import java.util.UUID;

/** Verifies owner lookup registration, exact response bytes, and uniform missing-payload errors. */
class RealtimePayloadRpcHandlerTest {

  private static final UUID PEER = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID THREAD = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID PAYLOAD = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final String EVENT_JSON =
      "{\"threadId\":\"11111111-1111-1111-1111-111111111111\",\"text\":\"界面\"}";

  @Test
  void registersTypedHandlerAndReturnsExactBufferedCanonicalEvent() throws IOException {
    NodeRpc rpc = mock(NodeRpc.class);
    RealtimePayloadBuffer buffer = new RealtimePayloadBuffer();
    RealtimePayloadRpcHandler handler = new RealtimePayloadRpcHandler(rpc, buffer);
    UUID payloadId = buffer.put(THREAD, EVENT_JSON).orElseThrow();

    assertEquals(
        EVENT_JSON, handler.fetch(PEER, new RealtimePayloadRpc.Request(payloadId)).canonicalJson());
    verify(rpc).register(eq(RealtimePayloadRpc.FETCH), any());
  }

  @Test
  void missingOrExpiredPayloadIsNotFoundWithoutLeakingPayloadData() {
    RealtimePayloadRpcHandler handler =
        new RealtimePayloadRpcHandler(mock(NodeRpc.class), new RealtimePayloadBuffer());

    NodeRpc.Failure failure =
        assertThrows(
            NodeRpc.Failure.class,
            () -> handler.fetch(PEER, new RealtimePayloadRpc.Request(PAYLOAD)));
    assertEquals("not_found", failure.code());
    assertFalse(failure.getMessage().contains(EVENT_JSON));
  }
}
