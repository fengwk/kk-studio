package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

class ExecutionSessionHistoryOperationTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void returnsProjectedThreadPageAndNullCursorWhenComplete() {
    UUID threadId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    Entry root =
        new Entry(UUID.randomUUID(), sessionId, null, new RootPayload(settings()), Instant.EPOCH);
    EntryPath path = new EntryPath(List.of(root));
    Execution execution = execution(threadId, sessionId);
    ExecutionSessionHistory histories = mock(ExecutionSessionHistory.class);
    when(histories.currentPath(execution, threadId)).thenReturn(path);

    var result =
        new ExecutionSessionHistoryOperation(histories, JSON).execute(execution, List.of());
    var response = JSON.readTree(result.getResultJson());

    assertThat(response.path("threadId").asString()).isEqualTo(threadId.toString());
    assertThat(response.path("items").size()).isEqualTo(1);
    assertThat(response.path("nextCursor").isNull()).isTrue();
  }

  @Test
  void rejectsCursorThatIsNotAPathEntry() {
    UUID threadId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    Entry root =
        new Entry(UUID.randomUUID(), sessionId, null, new RootPayload(settings()), Instant.EPOCH);
    Execution execution = execution(threadId, sessionId);
    ExecutionSessionHistory histories = mock(ExecutionSessionHistory.class);
    when(histories.currentPath(execution, threadId)).thenReturn(new EntryPath(List.of(root)));

    var result =
        new ExecutionSessionHistoryOperation(histories, JSON)
            .execute(execution, List.of("--cursor", UUID.randomUUID().toString()));

    assertThat(result.getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static Execution execution(UUID threadId, UUID sessionId) {
    return new Execution(
        UUID.randomUUID(),
        UUID.randomUUID(),
        sessionId,
        threadId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "/work");
  }

  private static BranchSettings settings() {
    return new BranchSettings("agent", new ExecutionSelection("local", "{}"));
  }
}
