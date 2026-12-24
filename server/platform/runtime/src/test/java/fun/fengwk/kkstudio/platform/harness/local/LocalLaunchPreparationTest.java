package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.harness.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnJournal.Prepared;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher.Publication;

import java.util.List;
import java.util.UUID;

class LocalLaunchPreparationTest {
  @Test
  void reusedSessionStillCarriesFreshFallbackHandoff() {
    var execution = mock(Execution.class);
    var inputs = mock(LocalInputMaterializer.class);
    var history = mock(HistoryTempMaterializer.class);
    var cut = UUID.randomUUID();
    var user =
        List.of(new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, "original user"));
    var prior =
        List.of(new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, "prior conversation"));
    when(inputs.materialize(execution, user))
        .thenReturn(new Prepared<>(new Input("original user", List.of()), List.of()));
    when(inputs.materialize(execution, prior))
        .thenReturn(new Prepared<>(new Input("handoff attachment", List.of()), List.of()));
    when(history.publishHandoff(execution, cut))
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
