package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionSessionHistory.FixedThreadHistory;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class ExecutionSessionExportOperationTest {
  @Test
  void markdownUsesVisiblePayloadAndContainsOnlyTheCapturedPrefix() {
    UUID session = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    Entry root =
        new Entry(UUID.randomUUID(), session, null, new RootPayload(settings()), Instant.EPOCH);
    Entry system =
        new Entry(
            UUID.randomUUID(),
            session,
            root.id(),
            new SystemPayload(Map.of("1-role", "private SYSTEM text"), List.of(), List.of(), true),
            Instant.EPOCH);
    Entry user =
        new Entry(
            UUID.randomUUID(),
            session,
            system.id(),
            new MessagePayload(AgentMessage.user("visible text"), null, null),
            Instant.EPOCH.plusSeconds(1));
    Entry assistant =
        new Entry(
            UUID.randomUUID(),
            session,
            user.id(),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(
                        new TextMessageContent("reply"),
                        new ToolCallMessageContent(
                            "native-call",
                            "Bash",
                            "native",
                            "{\"command\":\"pwd\"}",
                            "Print directory"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null),
            Instant.EPOCH.plusSeconds(2));
    Entry toolEntry =
        new Entry(
            UUID.randomUUID(),
            session,
            assistant.id(),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "native-call",
                            "Bash",
                            "native",
                            List.of(
                                new TextMessageContent("shared tool result"),
                                new ThinkingMessageContent("private tool reasoning")),
                            false,
                            "{}"))),
                null,
                new ToolResultMetadata(
                    UUID.randomUUID(),
                    assistant.id(),
                    0,
                    ToolResultStatus.SUCCEEDED,
                    null,
                    null,
                    "Bash")),
            Instant.EPOCH.plusSeconds(3));
    ThreadState thread =
        new ThreadState(
            threadId,
            session,
            null,
            toolEntry.id(),
            "0".repeat(64),
            "main",
            threadId,
            null,
            ThreadKind.USER,
            null,
            ThreadExecutionControl.RUNNABLE,
            0,
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH);

    var execution =
        new Execution(
            UUID.randomUUID(),
            UUID.randomUUID(),
            session,
            threadId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "/work");
    var histories = mock(ExecutionSessionHistory.class);
    when(histories.fixedSessionHistories(execution, session))
        .thenReturn(
            List.of(
                new FixedThreadHistory(thread, List.of(root, system, user, assistant, toolEntry))));
    String path = "/work/managed/history.md";
    var target =
        new TempExecutionTarget(
            execution.actor(),
            execution.space(),
            execution.session(),
            execution.environment(),
            execution.cwd());
    ExecutionTempPublisher publisher =
        (placement, name, content, size, sha256, mediaType) -> {
          assertThat(placement).isEqualTo(target);
          assertThat(name).isEqualTo("session-" + session + "-history.md");
          assertThat(new String(readAll(content), StandardCharsets.UTF_8))
              .contains(
                  "visible text",
                  "reply",
                  "Tool: Bash",
                  "{\"command\":\"pwd\"}",
                  "shared tool result")
              .doesNotContain("private SYSTEM text", "private tool reasoning");
          assertThat(size).isGreaterThan(0);
          assertThat(sha256).hasSize(64);
          assertThat(mediaType).isEqualTo("application/octet-stream");
          return new Publication(UUID.randomUUID(), name, path);
        };
    @SuppressWarnings("unchecked")
    ObjectProvider<ExecutionTempPublisher> publishers = mock(ObjectProvider.class);
    when(publishers.getObject()).thenReturn(publisher);
    var materializer = new HistoryTempMaterializer(mock(ObjectProvider.class), publishers);
    var json = JsonMapper.builder().build();
    var result =
        new ExecutionSessionExportOperation(histories, materializer, json)
            .execute(execution, List.of());
    assertThat(json.readTree(result.getResultJson()).path("path").asString()).isEqualTo(path);
  }

  private static byte[] readAll(InputStream input) {
    try {
      return input.readAllBytes();
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static BranchSettings settings() {
    return new BranchSettings(
        UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
        new ExecutionSelection("local", "{}"));
  }
}
