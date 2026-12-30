package fun.fengwk.kkstudio.platform.daemon.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.DaemonPresignedPut;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

class DaemonTransferCoordinatorTest {

  @Test
  void preservesPendingTicketHeaders() {
    for (var headers :
        List.of(
            Map.<String, String>of(), Map.of("If-None-Match", "*", "Content-Type", "text/plain"))) {
      var put = new DaemonPresignedPut("PUT", "https://storage.invalid/upload", headers, 1L);
      var pending = new DaemonResourceTicketService.Ticket.Pending(9103L, put);
      var frame =
          Envelope.newBuilder()
              .setMessageType(MessageType.RESOURCE_UPLOAD_TICKET)
              .setEnvironmentId(9102L)
              .setInvocationId(UUID.randomUUID().toString())
              .setResourceUploadTicket(
                  DaemonTransferCoordinator.toWireTicket(UUID.randomUUID(), pending))
              .build();
      var decoded = ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(frame));
      assertEquals(headers, decoded.getResourceUploadTicket().getPresignedPut().getHeadersMap());
    }
  }
}
