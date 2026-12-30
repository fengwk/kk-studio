package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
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
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionSessionHistory.FixedThreadHistory;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class ExecutionSessionExportOperationTest {
  private final Execution execution = new Execution(2L, 3L, 4L, 5L, 6L, 7L, 8L, "/work", 9L);
  private final Long targetThread = 9L;
  private final ExecutionLookup lookup = mock(ExecutionLookup.class);
  private final ExecutionSessionHistory histories = mock(ExecutionSessionHistory.class);
  private final ExecutionTempPublisher temp = mock(ExecutionTempPublisher.class);
  private final JsonMapper json = JsonMapper.builder().build();

  private ExecutionResult export(ExecutionTempPublisher publisher, String... args) {
    var operation =
        new ExecutionSessionExportOperation(new SessionExportService(histories, publisher), json);
    var call =
        ExecutionCall.newBuilder()
            .setOperation("session.export")
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(1)
                    .setControlId(execution.controlId())
                    .setCwd(execution.cwd()))
            .addAllArgs(List.of(args))
            .build();
    return new ExecutionOperations(ExecutionTestRequests.grants("READ"), lookup, List.of(operation))
        .handle(EnvironmentId.of(execution.environment()), call);
  }

  @Test
  void invalidArgumentsOrRevocationAfterAdmissionCannotReadHistory() {
    when(lookup.find(1L)).thenReturn(Optional.of(execution));
    assertThat(export(temp, "0").getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    assertThat(export(temp, "9", "10").getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    when(lookup.find(1L)).thenReturn(Optional.of(execution)).thenReturn(Optional.empty());
    assertThat(export(temp).getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verifyNoInteractions(histories, temp);
  }

  private FixedThreadHistory captured() {
    var thread = mock(ThreadState.class);
    when(thread.id()).thenReturn(targetThread);
    when(thread.name()).thenReturn("target");
    return new FixedThreadHistory(thread, List.of());
  }

  @Test
  void lostExecutionAfterCaptureDoesNotOpenTemp() {
    when(lookup.find(1L)).thenReturn(Optional.of(execution));
    when(histories.fixedThreadHistory(execution, targetThread))
        .thenAnswer(
            inv -> {
              when(lookup.find(1L)).thenReturn(Optional.empty());
              return captured();
            });
    when(histories.canQueryThread(execution, targetThread)).thenReturn(true);
    assertThat(export(temp, "9").getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verify(histories).fixedThreadHistory(execution, targetThread);
    verifyNoInteractions(temp);
  }

  @Test
  void hiddenTargetAfterCaptureDoesNotOpenTemp() {
    when(lookup.find(1L)).thenReturn(Optional.of(execution));
    var snapshot = captured();
    when(histories.fixedThreadHistory(execution, targetThread)).thenReturn(snapshot);
    when(histories.canQueryThread(execution, targetThread)).thenReturn(false);
    assertThat(export(temp, "9").getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verify(histories).canQueryThread(execution, targetThread);
    verifyNoInteractions(temp);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void losingExecutionOrTargetAtEofAbortsBeforeCommitWithoutRetry(boolean loseExecution) {
    when(lookup.find(1L)).thenReturn(Optional.of(execution));
    var snapshot = captured();
    when(histories.fixedThreadHistory(execution, targetThread)).thenReturn(snapshot);
    when(histories.canQueryThread(execution, targetThread)).thenReturn(true);
    when(temp.publish(
            eq(execution.tempTarget()), eq("thread-9-history.md"), any(), anyLong(), any(), any()))
        .thenAnswer(
            inv -> {
              InputStream stream = inv.getArgument(2);
              long size = inv.getArgument(3);
              assertThat(stream.readNBytes(Math.toIntExact(size))).hasSize(Math.toIntExact(size));
              if (loseExecution) {
                when(lookup.find(1L)).thenReturn(Optional.empty());
              } else {
                when(histories.canQueryThread(execution, targetThread)).thenReturn(false);
              }
              throw assertThrows(DomainException.class, stream::read);
            });
    var result = export(temp, "9");
    assertThat(result.getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    assertThat(result.getResultJson()).isEmpty();
    verify(temp).publish(any(), any(), any(), anyLong(), any(), any());
  }

  @Test
  void markdownUsesVisiblePayloadAndContainsOnlyTheCapturedPrefix() {
    Long session = execution.rootSession();
    Long threadId = execution.rootThread();
    Entry root = new Entry(nextId(), session, null, new RootPayload(settings()), Instant.EPOCH);
    Entry system =
        new Entry(
            nextId(),
            session,
            root.id(),
            new SystemPayload(Map.of("1-role", "private SYSTEM text"), List.of(), List.of(), true),
            Instant.EPOCH);
    Entry user =
        new Entry(
            nextId(),
            session,
            system.id(),
            new MessagePayload(AgentMessage.user("visible text"), null, null),
            Instant.EPOCH.plusSeconds(1));
    Entry assistant =
        new Entry(
            nextId(),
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
            nextId(),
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
                    nextId(), assistant.id(), 0, ToolResultStatus.SUCCEEDED, null, null)),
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

    when(lookup.find(1L)).thenReturn(Optional.of(execution));
    when(histories.canQueryThread(execution, threadId)).thenReturn(true);
    when(histories.fixedThreadHistory(execution, threadId))
        .thenReturn(
            new FixedThreadHistory(thread, List.of(root, system, user, assistant, toolEntry)));
    String path = "/work/managed/history.md";
    var target =
        new TempExecutionTarget(
            execution.actor(),
            execution.space(),
            execution.rootSession(),
            execution.rootThread(),
            execution.environment(),
            execution.cwd());
    ExecutionTempPublisher publisher =
        (placement, name, content, size, sha256, mediaType) -> {
          assertThat(placement).isEqualTo(target);
          assertThat(name).isEqualTo("thread-" + threadId + "-history.md");
          byte[] bytes = readAll(content);
          assertThat(size).isEqualTo(bytes.length);
          assertThat(sha256).isEqualTo(Sha256.hex(bytes));
          assertThat(new String(bytes, StandardCharsets.UTF_8))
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
    var result = export(publisher);
    assertThat(json.readTree(result.getResultJson()).path("path").asString()).isEqualTo(path);
  }

  private static byte[] readAll(InputStream input) {
    try {
      var bytes = input.readAllBytes();
      assertThat(input.read()).isEqualTo(-1);
      return bytes;
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static BranchSettings settings() {
    return new BranchSettings(nextId(), new ExecutionSelection("local", "{}"));
  }
}
