package fun.fengwk.kkstudio.harness.codec;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.session.*;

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
            "agent",
            UUID.randomUUID(),
            "partial",
            "error");
    assertEquals(job, JobReceiptJsonCodec.decode(JobReceiptJsonCodec.encode(job)));
    var message =
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("unchanged")));
    var payload =
        new NotificationCommandPayload(
            UUID.randomUUID(), NotificationKind.JOB_RESULT, UUID.randomUUID(), message, job, null);
    assertEquals(
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        ThreadCommandPayloadJsonCodec.requestHash(payload));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NotificationPayload(
                UUID.randomUUID(), NotificationKind.JOB_RESULT, UUID.randomUUID(), message, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NotificationPayload(
                UUID.randomUUID(), NotificationKind.TASK_BUDGET, UUID.randomUUID(), message, job));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NotificationCommandPayload(
                UUID.randomUUID(),
                NotificationKind.JOB_RESULT,
                UUID.randomUUID(),
                message,
                null,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NotificationCommandPayload(
                UUID.randomUUID(),
                NotificationKind.TASK_BUDGET,
                UUID.randomUUID(),
                message,
                job,
                null));
    var node = (ObjectNode) JobReceiptJsonCodec.encode(job);
    node.put("extra", true);
    assertThrows(IllegalArgumentException.class, () -> JobReceiptJsonCodec.decode(node));
  }
}
