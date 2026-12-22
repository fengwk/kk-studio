package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.platform.harness.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionSessionHistory.FixedThreadHistory;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher.Publication;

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
            new MessagePayload(
                AgentMessage.user("visible text"),
                null,
                null,
                "private injected context",
                List.of()),
            Instant.EPOCH.plusSeconds(1));
    Entry assistant =
        new Entry(
            UUID.randomUUID(),
            session,
            user.id(),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("reply"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null,
                null,
                List.of(
                    new NativeToolCall(
                        "commandExecution",
                        "private input",
                        "[]",
                        "ok",
                        0,
                        List.of("private path")))),
            Instant.EPOCH.plusSeconds(2));
    ThreadState thread =
        new ThreadState(
            threadId,
            session,
            null,
            assistant.id(),
            "0".repeat(64),
            "main",
            threadId,
            null,
            ThreadKind.USER,
            ThreadConstraints.NONE,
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
            List.of(new FixedThreadHistory(thread, List.of(root, system, user, assistant))));
    String path = "/work/managed/history.md";
    var materializer =
        new HistoryTempMaterializer(
            null,
            (placement, name, content, size, sha256, mediaType) -> {
              assertThat(placement).isEqualTo(execution);
              assertThat(name).isEqualTo("session-" + session + "-history.md");
              assertThat(new String(readAll(content), StandardCharsets.UTF_8))
                  .contains(
                      "visible text",
                      "reply",
                      "SHELL: COMPLETED; input RECORDED; output EMPTY; file changes: 1; exit code: 0")
                  .doesNotContain(
                      "private injected context",
                      "private input",
                      "private path",
                      "private SYSTEM text");
              assertThat(size).isGreaterThan(0);
              assertThat(sha256).hasSize(64);
              assertThat(mediaType).isEqualTo("application/octet-stream");
              return new Publication(UUID.randomUUID(), name, path);
            });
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
    return new BranchSettings("agent", new ExecutionSelection("local", "{}"));
  }
}
