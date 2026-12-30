package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.history.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.util.List;
import java.util.UUID;

class LocalLaunchPreparationTest {
  @Test
  void reusedSessionStillCarriesFreshFallbackHandoff() {
    var turn = id(1);
    var actor = id(2);
    var session = id(3);
    var rootSession = id(4);
    var root = id(5);
    var space = id(6);
    var environment = id(7);
    var execution =
        new Execution(
            turn, actor, session, rootSession, root, space, environment, "/workspace", null);
    var target =
        new TempExecutionTarget(actor, space, rootSession, root, environment, "/workspace");
    var inputs = mock(LocalInputMaterializer.class);
    var history = mock(HistoryTempMaterializer.class);
    var cut = id(8);
    var user =
        List.of(new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "original user"));
    var prior =
        List.of(
            new LocalTurnPlan.Input(
                LocalTurnPlan.InputType.TEXT, null, null, "prior conversation"));
    when(inputs.materialize(execution, user))
        .thenReturn(new Prepared<>(new Input("original user", List.of()), List.of()));
    when(inputs.materialize(execution, prior))
        .thenReturn(new Prepared<>(new Input("handoff attachment", List.of()), List.of()));
    when(history.publishHandoff(session, target, cut))
        .thenReturn(new Publication(UUID.randomUUID(), "history.md", "/private/history.md"));
    var plan =
        new LocalTurnPlan(
            "claude",
            "",
            "",
            "",
            List.of(),
            "/workspace",
            "native-session",
            "platform prefix",
            "",
            user,
            false);
    var preparation =
        new LocalLaunchPreparation(mock(HarnessTurnAuthorization.class), inputs, history);
    var prepared = preparation.prepare(execution, plan, cut, "conversation summary", prior).value();
    assertEquals("native-session", prepared.plan().nativeSessionId());
    assertEquals("original user", prepared.input().text());
    assertTrue(prepared.plan().freshSessionPrefix().startsWith("platform prefix\n\n"));
    assertTrue(prepared.plan().freshSessionPrefix().contains("conversation summary"));
    assertTrue(prepared.plan().freshSessionPrefix().contains("handoff attachment"));
  }
}
