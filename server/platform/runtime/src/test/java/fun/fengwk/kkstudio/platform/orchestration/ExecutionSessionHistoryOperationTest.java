package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        new ExecutionSessionHistoryOperation(histories, catalog(), JSON)
            .execute(execution, List.of());
    var response = JSON.readTree(result.getResultJson());

    assertThat(response.path("threadId").asString()).isEqualTo(threadId.toString());
    assertThat(response.path("items").size()).isEqualTo(1);
    assertThat(response.path("nextCursor").isNull()).isTrue();
  }

  @Test
  void keepsNamesInTurnStartSettingsWithoutIdentity() {
    UUID threadId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    BranchSettings settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("local", "{\"model\":\"lm\",\"secret\":\"hidden\"}"));
    Entry root =
        new Entry(UUID.randomUUID(), sessionId, null, new RootPayload(settings), Instant.EPOCH);
    Entry start =
        new Entry(
            UUID.randomUUID(),
            sessionId,
            root.id(),
            new TurnStartPayload(
                TurnStartReason.INPUT,
                settings,
                UUID.randomUUID(),
                null,
                new TurnIdentity(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    new UUID(0L, 999L),
                    new TurnIdentity.AgentRef(settings.agentId(), UUID.randomUUID(), "local"),
                    new TurnIdentity.Placement(UUID.randomUUID(), new UUID(0L, 998L), "/work"),
                    List.of(),
                    1L)),
            Instant.EPOCH);
    EntryPath path = new EntryPath(List.of(root, start));
    Execution execution = execution(threadId, sessionId);
    ExecutionSessionHistory histories = mock(ExecutionSessionHistory.class);
    when(histories.currentPath(execution, threadId)).thenReturn(path);
    HarnessResponseCatalog catalog = mock(HarnessResponseCatalog.class);
    when(catalog.lookup(any(), any(), any()))
        .thenReturn(
            new HarnessResponseCatalog.Lookup(
                Map.of(settings.agentId(), "shared-agent"),
                Map.of(),
                Map.of(),
                Map.of(
                    settings,
                    new HarnessResponseCatalog.BranchView(
                        "local", "claude", "high", "gpt-5", null)),
                driver -> Set.of("model")));

    var result =
        new ExecutionSessionHistoryOperation(histories, catalog, JSON)
            .execute(execution, List.of());
    var response = JSON.readTree(result.getResultJson());

    var startPayload = response.path("items").get(1).path("payload");
    assertThat(startPayload.has("identity")).isFalse();
    assertThat(startPayload.path("controlId").asString())
        .isEqualTo(((TurnStartPayload) start.payload()).identity().controlId().toString());
    assertThat(startPayload.path("controlId").asString()).isNotEqualTo(start.id().toString());
    assertThat(startPayload.has("turnId")).isFalse();
    var settingsNode = startPayload.path("settings");
    assertThat(settingsNode.path("agentId").asString()).isEqualTo(settings.agentId().toString());
    assertThat(settingsNode.path("agentName").asString()).isEqualTo("shared-agent");
    assertThat(settingsNode.path("execution").path("driver").asString()).isEqualTo("local");
    assertThat(settingsNode.path("execution").path("modelName").asString()).isEqualTo("gpt-5");
    assertThat(settingsNode.path("execution").path("settings").path("model").asString())
        .isEqualTo("lm");
    assertThat(settingsNode.path("execution").path("settings").has("secret")).isFalse();
    assertThat(settingsNode.path("execution").toString()).doesNotContain("hidden");
    assertThat(settingsNode.has("modelName")).isFalse();
    assertThat(settingsNode.has("variant")).isFalse();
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
        new ExecutionSessionHistoryOperation(histories, catalog(), JSON)
            .execute(execution, List.of("--cursor", UUID.randomUUID().toString()));

    assertThat(result.getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static HarnessResponseCatalog catalog() {
    HarnessResponseCatalog catalog = mock(HarnessResponseCatalog.class);
    when(catalog.lookup(any(), any(), any()))
        .thenReturn(
            new HarnessResponseCatalog.Lookup(
                Map.of(), Map.of(), Map.of(), Map.of(), driver -> Set.of("model", "effort")));
    return catalog;
  }

  private static Execution execution(UUID threadId, UUID sessionId) {
    return new Execution(
        UUID.randomUUID(),
        UUID.randomUUID(),
        sessionId,
        sessionId,
        threadId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "/work");
  }

  private static BranchSettings settings() {
    return new BranchSettings(
        UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
        new ExecutionSelection("local", "{}"));
  }
}
