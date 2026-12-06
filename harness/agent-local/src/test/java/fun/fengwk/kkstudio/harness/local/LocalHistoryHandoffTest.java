package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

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
    var settings = new BranchSettings("agent", new ExecutionSelection("local", "{}"));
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
                    null,
                    "private injected context",
                    List.of()),
                Instant.EPOCH));

    String path = "/work/.kk-studio/temp/env/entry/history.md";
    String context =
        LocalHistoryHandoff.context(LocalHistoryHandoff.summarize(new EntryPath(entries)), path);
    assertTrue(context.contains("continue this task"));
    assertFalse(context.contains("private injected context"));
    assertTrue(context.startsWith("<handoff_context>"));
    assertTrue(context.contains(path));
  }
}
