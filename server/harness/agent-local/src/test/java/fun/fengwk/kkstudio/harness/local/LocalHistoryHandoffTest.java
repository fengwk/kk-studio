package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class LocalHistoryHandoffTest {

  @Test
  void usesAcceptedHeadAndExcludesPrivateInjectedContext() {
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    UUID startId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID ownerThreadId = UUID.randomUUID();
    var settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("local", "{}"));
    var entries =
        List.of(
            new Entry(rootId, sessionId, null, new RootPayload(settings), Instant.EPOCH),
            new Entry(
                startId,
                sessionId,
                rootId,
                new TurnStartPayload(TurnStartReason.INPUT, settings, ownerThreadId),
                Instant.EPOCH),
            new Entry(
                userId,
                sessionId,
                startId,
                new MessagePayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(new TextMessageContent("continue this task"))),
                    null,
                    null),
                Instant.EPOCH));

    String context =
        LocalHistoryHandoff.context(LocalHistoryHandoff.summarize(new EntryPath(entries)));
    assertTrue(context.contains("continue this task"));
    assertFalse(context.contains("private injected context"));
    assertTrue(context.startsWith("<handoff_context>"));
    assertFalse(context.contains("Full history:"));
  }

  /** 任务结果通知与 Builtin 模型输入使用同一文本。 */
  @Test
  void includesJobResultNotificationAsModelInputText() {
    var notification =
        new NotificationPayload(
            UUID.randomUUID(),
            NotificationKind.JOB_RESULT,
            UUID.randomUUID(),
            new JobReceipt(
                "job-1",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "build",
                null,
                null,
                "artifact ready",
                null),
            null);
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    var settings = new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}"));
    var path =
        new EntryPath(
            List.of(
                new Entry(rootId, sessionId, null, new RootPayload(settings), Instant.EPOCH),
                new Entry(UUID.randomUUID(), sessionId, rootId, notification, Instant.EPOCH)));

    assertEquals(
        "USER: " + NotificationText.modelInput(notification), LocalHistoryHandoff.summarize(path));
  }
}
