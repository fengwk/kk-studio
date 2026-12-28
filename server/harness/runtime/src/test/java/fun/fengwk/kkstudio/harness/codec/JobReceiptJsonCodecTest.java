package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.job.*;

import java.util.*;

class JobReceiptJsonCodecTest {
  @Test
  void roundTripAndStableHash() {
    var job =
        new JobReceipt(
            "job",
            JobKind.SUBAGENT,
            JobStatus.FAILED,
            "agent",
            "model-call",
            UUID.randomUUID(),
            "partial",
            "error",
            null);
    assertEquals(job, JobReceiptJsonCodec.decode(JobReceiptJsonCodec.encode(job)));
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                UUID.randomUUID(), NotificationKind.JOB_RESULT, UUID.randomUUID(), job, null));
    var codec = new ThreadCommandPayloadJsonCodec();
    var stored = codec.encode(payload);
    var decoded = codec.decode(ThreadCommandType.NOTIFICATION, stored);
    assertEquals(payload, decoded);
    assertEquals(
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        ThreadCommandPayloadJsonCodec.requestHash(decoded));
    assertEquals(stored, new HistoryEntryPayloadJsonCodec().encode(payload.notification()));
    assertFalse(codec.encodeNode(payload).has("message"));
    assertThrows(NullPointerException.class, () -> new NotificationCommandPayload(null));
    for (var kind : NotificationKind.values()) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new NotificationPayload(UUID.randomUUID(), kind, UUID.randomUUID(), null, null));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new NotificationPayload(
                  UUID.randomUUID(), kind, UUID.randomUUID(), job, new TaskBudget(1, 2)));
    }
    assertThrows(IllegalArgumentException.class, () -> new TaskBudget(-1, 1));
    assertThrows(IllegalArgumentException.class, () -> new TaskBudget(0, 0));
    var node = (ObjectNode) JobReceiptJsonCodec.encode(job);
    node.put("extra", true);
    assertThrows(IllegalArgumentException.class, () -> JobReceiptJsonCodec.decode(node));
  }
}
