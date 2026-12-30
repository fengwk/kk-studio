package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.TestIds.id;
import static fun.fengwk.kkstudio.harness.local.TestIds.key;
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
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

class LocalHistoryHandoffTest {

  @Test
  void usesAcceptedHeadAndExcludesPrivateInjectedContext() {
    Long sessionId = id(1001);
    Long rootId = id(1002);
    Long startId = id(1003);
    Long userId = id(1004);
    Long ownerThreadId = id(1005);
    var settings = new BranchSettings(id(101), new ExecutionSelection("local", "{}"));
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
    Long sessionId = id(1006);
    Long rootId = id(1007);
    Long systemId = id(1008);
    Long startId = id(1009);
    Long userId = id(1010);
    Long assistantId = id(1011);
    var settings = new BranchSettings(id(1012), new ExecutionSelection("local", "{}"));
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
                    new AttachmentMessageContent(id(1013), null),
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
                    new TurnStartPayload(TurnStartReason.INPUT, settings, id(1014)),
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
    var settings = new BranchSettings(id(1015), new ExecutionSelection("local", "{}"));
    var identity =
        new TurnIdentity(
            id(1016),
            id(1017),
            id(1018),
            new TurnIdentity.AgentRef(settings.agentId(), id(1019), "local"),
            null,
            List.of(),
            0);
    List<AgentMessage> input = new ArrayList<>();
    for (int i = 1; i <= 8; i++) {
      input.add(AgentMessage.user("m" + i));
    }
    var launch = NativeLaunchPayload.execution(identity, settings, id(1020), input);
    Long sessionId = id(1021);
    Long rootId = id(1022);
    Long launchId = id(1023);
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
            key(1024),
            NotificationKind.JOB_RESULT,
            id(1025),
            new JobReceipt(
                "job-1",
                JobKind.SHELL,
                JobStatus.COMPLETED,
                "build",
                null,
                null,
                "artifact ready",
                null,
                null,
                JobSource.NATIVE),
            null);
    Long sessionId = id(1026);
    Long rootId = id(1027);
    var settings = new BranchSettings(id(1028), new ExecutionSelection("local", "{}"));
    var path =
        new EntryPath(
            List.of(
                new Entry(rootId, sessionId, null, new RootPayload(settings), Instant.EPOCH),
                new Entry(id(1029), sessionId, rootId, notification, Instant.EPOCH)));

    assertEquals(
        "USER: " + NotificationText.modelInput(notification), LocalHistoryHandoff.summarize(path));
  }
}
