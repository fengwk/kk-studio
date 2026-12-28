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
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    assertTrue(context.startsWith("<handoff_context>"));
  }

  @Test
  void excludesThinkingAttachmentsAndSystemPrompts() {
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    UUID systemId = UUID.randomUUID();
    UUID startId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID assistantId = UUID.randomUUID();
    var settings = new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}"));
    var assistant =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(
                    new TextMessageContent("visible reply"),
                    new ThinkingMessageContent("private-thought"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
            null);
    var userWithUpload =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new AttachmentMessageContent(UUID.randomUUID(), null),
                    new TextMessageContent("next step"))),
            null,
            null);
    var path =
        new EntryPath(
            List.of(
                new Entry(rootId, sessionId, null, new RootPayload(settings), Instant.EPOCH),
                new Entry(
                    systemId,
                    sessionId,
                    rootId,
                    new SystemPayload(
                        Map.of("private", "frozen-system-prompt"),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        true),
                    Instant.EPOCH),
                new Entry(
                    startId,
                    sessionId,
                    systemId,
                    new TurnStartPayload(TurnStartReason.INPUT, settings, UUID.randomUUID()),
                    Instant.EPOCH),
                new Entry(userId, sessionId, startId, userWithUpload, Instant.EPOCH),
                new Entry(assistantId, sessionId, userId, assistant, Instant.EPOCH)));

    String summary = LocalHistoryHandoff.summarize(path);
    assertTrue(summary.contains("visible reply"));
    assertTrue(summary.contains("next step"));
    assertFalse(summary.contains("private-thought"));
    assertFalse(summary.contains("frozen-system-prompt"));
  }

  @Test
  void summarizeStopsAtLastSixIncludingMultiMessageLaunchInReverseThenForwardOrder() {
    var settings = new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}"));
    var identity =
        new TurnIdentity(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            new TurnIdentity.AgentRef(settings.agentId(), UUID.randomUUID(), "local"),
            null,
            List.of(),
            0);
    List<AgentMessage> input = new ArrayList<>();
    for (int i = 1; i <= 8; i++) {
      input.add(AgentMessage.user("m" + i));
    }
    var launch = NativeLaunchPayload.execution(identity, settings, UUID.randomUUID(), input);
    UUID sessionId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    UUID launchId = UUID.randomUUID();
    var path =
        new EntryPath(
            List.of(
                new Entry(rootId, sessionId, null, new RootPayload(settings), Instant.EPOCH),
                new Entry(launchId, sessionId, rootId, launch, Instant.EPOCH)));
    assertEquals(
        "USER: m3\nUSER: m4\nUSER: m5\nUSER: m6\nUSER: m7\nUSER: m8",
        LocalHistoryHandoff.summarize(path));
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
                null,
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
