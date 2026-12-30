package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.ExecutionTestRequests.admitted;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

class ExecutionThreadStatusOperationTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Long ACTOR = nextId();
  private static final Long SPACE = nextId();
  private static final Long SESSION = nextId();
  private static final Long ROOT = nextId();
  private static final Long HEAD = nextId();
  private static final Long ENV = nextId();

  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final PublicThreadHistoryQuery query = mock(PublicThreadHistoryQuery.class);
  private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
  private final ExecutionSessionHistory histories =
      new ExecutionSessionHistory(runtimes, access, query, jdbc);
  private final ExecutionThreadStatusOperation operation =
      new ExecutionThreadStatusOperation(histories, JSON);
  private final ExecutionOperations.Operation executionShow = operation.executionThreadExecution();
  private final ExecutionThreadHistoryOperation history =
      new ExecutionThreadHistoryOperation(histories, JSON);
  private final Execution execution =
      new Execution(nextId(), ACTOR, SESSION, SESSION, ROOT, SPACE, ENV, "/work", null);
  private final Placement placement = new Placement(SPACE, ENV, "/work");

  @Test
  void returnsAllFourRuntimeStatesAndHeadWithoutPrivateFields() throws Exception {
    when(runtimes.getObject()).thenReturn(runtime);
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    ThreadState thread = thread(ROOT, SESSION, null, ThreadKind.USER, HEAD);
    when(runtime.findThreadState(ROOT)).thenReturn(Optional.of(thread));
    TurnIdentity active =
        new TurnIdentity(
            nextId(),
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(nextId(), ACTOR, "builtin"),
            new TurnIdentity.Placement(ENV, ACTOR, "/work"),
            List.of());

    for (ThreadRuntimeStatus state : ThreadRuntimeStatus.values()) {
      when(runtime.getThreadStatuses(List.of(ROOT)))
          .thenReturn(
              List.of(
                  new ThreadStatus(
                      thread, state, state == ThreadRuntimeStatus.WAITING ? null : active)));
      var result = executionShow.execute(admitted(execution, List.of(ROOT.toString())));

      assertThat(result.hasResultJson()).isTrue();
      var node = JSON.readTree(result.getResultJson());
      assertThat(node.path("threadId").isString()).isTrue();
      assertThat(node.path("threadId").asString()).isEqualTo(ROOT.toString());
      assertThat(node.path("sessionId").asString()).isEqualTo(SESSION.toString());
      assertThat(node.path("status").asString()).isEqualTo(state.name());
      assertThat(node.path("headEntryId").asString()).isEqualTo(HEAD.toString());
      if (state == ThreadRuntimeStatus.IDLE || state == ThreadRuntimeStatus.WAITING) {
        assertThat(node.path("activeControlId").isNull()).isTrue();
        assertThat(node.path("agent").isNull()).isTrue();
        assertThat(node.path("waiting").isNull()).isTrue();
      } else {
        assertThat(node.path("activeControlId").asString())
            .isEqualTo(active.controlId().toString());
        assertThat(node.path("agent").path("id").asString())
            .isEqualTo(active.agent().agentId().toString());
      }
      assertThat(node.has("activeTurnId")).isFalse();
      assertThat(node.path("version").asLong()).isEqualTo(thread.version());
      assertThat(node.path("updatedAt").isString()).isTrue();
      assertThat(node.has("yoloEnabledBy")).isFalse();
      assertThat(node.has("creationRequestHash")).isFalse();
      assertThat(node.has("executionControl")).isFalse();
    }
  }

  @Test
  void defaultsToRootThreadAndNullActiveTurn() throws Exception {
    when(runtimes.getObject()).thenReturn(runtime);
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    ThreadState root = thread(ROOT, SESSION, null, ThreadKind.USER, HEAD);
    when(runtime.findThreadState(ROOT)).thenReturn(Optional.of(root));
    when(runtime.getThreadStatuses(List.of(ROOT)))
        .thenReturn(List.of(new ThreadStatus(root, ThreadRuntimeStatus.IDLE, null)));

    var node = JSON.readTree(executionShow.execute(admitted(execution, List.of())).getResultJson());

    assertThat(node.path("threadId").asString()).isEqualTo(ROOT.toString());
    var branch = JSON.readTree(operation.execute(admitted(execution, List.of())).getResultJson());
    assertThat(branch.path("threadId").asString()).isEqualTo(ROOT.toString());
    assertThat(branch.has("activeControlId")).isFalse();
    assertThat(node.path("status").asString()).isEqualTo("IDLE");
    assertThat(node.path("activeControlId").isNull()).isTrue();
    assertThat(node.has("activeTurnId")).isFalse();
  }

  @Test
  void hidesInternalForeignSpaceAndMissingThreads() {
    when(runtimes.getObject()).thenReturn(runtime);
    Long subId = nextId();
    ThreadState sub = thread(subId, SESSION, ROOT, ThreadKind.SUBAGENT, nextId());
    when(runtime.findThreadState(subId)).thenReturn(Optional.of(sub));
    Long foreign = nextId();
    ThreadState other = thread(foreign, nextId(), null, ThreadKind.USER, nextId());
    when(runtime.findThreadState(foreign)).thenReturn(Optional.of(other));
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    when(access.visiblePlacement(ACTOR, other.sessionId())).thenReturn(Optional.empty());

    when(runtime.findThreadState(ROOT))
        .thenReturn(Optional.of(thread(ROOT, SESSION, null, ThreadKind.USER, HEAD)));
    Long revoked = nextId();
    when(runtime.findThreadState(revoked))
        .thenReturn(Optional.of(thread(revoked, nextId(), null, ThreadKind.USER, nextId())));
    for (Long hidden : List.of(subId, foreign, revoked, nextId())) {
      assertThat(operation.execute(admitted(execution, List.of(hidden.toString()))).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      var response = history.execute(admitted(execution, List.of(hidden.toString())));
      assertThat(response.getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      assertThat(response.hasResultJson()).isFalse();
    }
    verify(runtime, never()).getThreadStatuses(any());
    verify(runtime, never()).getThreadHistory(any());
    verifyNoInteractions(query);
  }

  @Test
  void rechecksRootEvenWhenTargetIsVisible() {
    when(runtimes.getObject()).thenReturn(runtime);
    when(runtime.findThreadState(ROOT))
        .thenReturn(Optional.of(thread(ROOT, SESSION, null, ThreadKind.USER, HEAD)));
    Long target = nextId();
    Long session = nextId();
    var visible = thread(target, session, null, ThreadKind.USER, nextId());
    when(runtime.findThreadState(target)).thenReturn(Optional.of(visible));
    when(access.visiblePlacement(ACTOR, session))
        .thenReturn(Optional.of(new Placement(nextId(), ENV, "/other")));
    when(runtime.getThreadStatuses(List.of(target)))
        .thenReturn(List.of(new ThreadStatus(visible, ThreadRuntimeStatus.IDLE, null)));
    when(query.history(target, null, false, 20, 160))
        .thenReturn(new PublicThreadHistoryQuery.Rows(true, false, false, List.of()));
    var args = List.of(target.toString());
    assertThat(operation.execute(admitted(execution, args)).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    assertThat(history.execute(admitted(execution, args)).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    verify(runtime, never()).getThreadStatuses(any());
    verifyNoInteractions(query);

    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    var status = JSON.readTree(operation.execute(admitted(execution, args)).getResultJson());
    assertThat(status.path("threadId").asString()).isEqualTo(target.toString());
    var page = JSON.readTree(history.execute(admitted(execution, args)).getResultJson());
    assertThat(page.path("items").isArray()).isTrue();
    assertThat(page.path("items").size()).isZero();
    assertThat(page.path("nextFrom").isNull()).isTrue();
    assertThat(page.path("omitted").isNull()).isTrue();
  }

  @Test
  void rejectsMissingOrMismatchedStatus() {
    when(runtimes.getObject()).thenReturn(runtime);
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    when(runtime.findThreadState(ROOT))
        .thenReturn(Optional.of(thread(ROOT, SESSION, null, ThreadKind.USER, HEAD)));
    var other = thread(nextId(), SESSION, null, ThreadKind.USER, nextId());
    when(runtime.getThreadStatuses(List.of(ROOT)))
        .thenReturn(List.of())
        .thenReturn(List.of(new ThreadStatus(other, ThreadRuntimeStatus.IDLE, null)));
    for (var args : List.of(List.<String>of(), List.of(ROOT.toString()))) {
      assertThat(operation.execute(admitted(execution, args)).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
  }

  @Test
  void hidesWaitingDetailsForOtherActorsOrSpacesBeforeLookingUpAgentOrCounts() {
    when(runtimes.getObject()).thenReturn(runtime);
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    var root = thread(ROOT, SESSION, null, ThreadKind.USER, HEAD);
    when(runtime.findThreadState(ROOT)).thenReturn(Optional.of(root));
    for (Long actor : List.of(ACTOR, nextId())) {
      var active =
          new TurnIdentity(
              nextId(),
              actor,
              actor.equals(ACTOR) ? nextId() : SPACE,
              new TurnIdentity.AgentRef(nextId(), ACTOR, "builtin"),
              new TurnIdentity.Placement(ENV, ACTOR, "/work"),
              List.of());
      when(runtime.getThreadStatuses(List.of(ROOT)))
          .thenReturn(List.of(new ThreadStatus(root, ThreadRuntimeStatus.WAITING, active)));
      var status =
          JSON.readTree(executionShow.execute(admitted(execution, List.of())).getResultJson());
      assertThat(status.path("status").asString()).isEqualTo("WAITING");
      assertThat(status.path("activeControlId").isNull()).isTrue();
      assertThat(status.path("agent").isNull()).isTrue();
      assertThat(status.path("waiting").isNull()).isTrue();
    }
    verifyNoInteractions(jdbc);
  }

  @Test
  void checksVisibilityOnceAndValidatesArgumentsBeforeReading() {
    when(runtimes.getObject()).thenReturn(runtime);
    ThreadState root = thread(ROOT, SESSION, null, ThreadKind.USER, HEAD);
    when(runtime.findThreadState(ROOT)).thenReturn(Optional.of(root));
    when(runtime.getThreadStatuses(List.of(ROOT)))
        .thenReturn(List.of(new ThreadStatus(root, ThreadRuntimeStatus.IDLE, null)));
    when(access.visiblePlacement(ACTOR, SESSION)).thenReturn(Optional.of(placement));
    assertThat(operation.execute(admitted(execution, List.of())).hasResultJson()).isTrue();
    verify(access, times(1)).visiblePlacement(ACTOR, SESSION);

    for (List<String> bad :
        List.of(
            List.of("--thread"),
            List.of("--thread", "not-an-id"),
            List.of("01"),
            List.of("0"),
            List.of("9223372036854775808"),
            List.of("--thread", ROOT.toString()),
            List.of("--cursor", nextId().toString()),
            List.of("--thread", ROOT.toString(), "--thread", ROOT.toString()))) {
      assertThat(operation.execute(admitted(execution, bad)).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    verify(access, times(1)).visiblePlacement(ACTOR, SESSION);
  }

  private static ThreadState thread(
      Long id, Long session, Long parent, ThreadKind kind, Long head) {
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    return new ThreadState(
        id,
        session,
        parent,
        head,
        kind == ThreadKind.USER
            ? "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            : null,
        "main",
        parent == null ? id : parent,
        null,
        kind,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        3,
        now,
        now);
  }
}
