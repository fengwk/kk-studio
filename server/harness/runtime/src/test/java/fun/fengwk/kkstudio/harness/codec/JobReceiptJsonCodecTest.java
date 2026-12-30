package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.job.JobKind;

import java.util.*;
import java.util.List;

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
                  UUID.randomUUID(),
                  kind,
                  UUID.randomUUID(),
                  job,
                  new JobWaitReminder(
                      1, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 2, "Shell job")))));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new JobWaitReminder(
                -1, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 1, "Shell job"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new JobWaitReminder(
                0, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 0, "Shell job"))));
    var node = (ObjectNode) JobReceiptJsonCodec.encode(job);
    node.put("extra", true);
    assertThrows(IllegalArgumentException.class, () -> JobReceiptJsonCodec.decode(node));
  }
}
