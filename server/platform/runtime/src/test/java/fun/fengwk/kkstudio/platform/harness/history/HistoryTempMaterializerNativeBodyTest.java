package fun.fengwk.kkstudio.platform.harness.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.platform.harness.history.HistoryTempMaterializer.Section;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Export/handoff Markdown includes native launch and unanswered body once, without raw errors. */
class HistoryTempMaterializerNativeBodyTest {

  @Test
  void exportedMarkdownCarriesLaunchAndUnansweredTextOnce() throws Exception {
    UUID sessionId = UUID.randomUUID();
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
    List<Entry> entries =
        List.of(
            new Entry(
                UUID.randomUUID(), sessionId, null, new RootPayload(settings), Instant.EPOCH));
    List<Entry> full = new ArrayList<>(entries);
    UUID launchId = UUID.randomUUID();
    full.add(
        new Entry(
            launchId,
            sessionId,
            entries.getFirst().id(),
            NativeLaunchPayload.execution(
                identity,
                settings,
                UUID.randomUUID(),
                List.of(AgentMessage.user("launch export body"))),
            Instant.EPOCH));
    full.add(
        new Entry(
            UUID.randomUUID(),
            sessionId,
            launchId,
            NativeTerminalPayload.execution(
                identity,
                UUID.randomUUID(),
                NativeTerminalStatus.FAILED,
                new AssistantError("LAUNCH_FAILED", "raw private export failure"),
                List.of(AgentMessage.user("unanswered export steer"))),
            Instant.EPOCH));

    ExecutionTempPublisher publisher = mock(ExecutionTempPublisher.class);
    ObjectProvider<ExecutionTempPublisher> temp = mock(ObjectProvider.class);
    when(temp.getObject()).thenReturn(publisher);
    AtomicReference<String> markdown = new AtomicReference<>();
    when(publisher.publish(any(), anyString(), any(byte[].class)))
        .thenAnswer(
            call -> {
              markdown.set(new String(call.getArgument(2, byte[].class), StandardCharsets.UTF_8));
              return new ExecutionTempPublisher.Publication(
                  UUID.randomUUID(), call.getArgument(1), "temp/export.md");
            });

    var materializer = new HistoryTempMaterializer(mock(ObjectProvider.class), temp);
    materializer.publish(
        mock(TempExecutionTarget.class), "export.md", List.of(new Section("Thread", full)));

    String out = markdown.get();
    assertEquals(1, occurrences(out, "launch export body"));
    assertEquals(1, occurrences(out, "unanswered export steer"));
    assertFalse(out.contains("raw private export failure"));
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int from = 0;
    while (true) {
      int index = text.indexOf(needle, from);
      if (index < 0) {
        return count;
      }
      count++;
      from = index + needle.length();
    }
  }
}
