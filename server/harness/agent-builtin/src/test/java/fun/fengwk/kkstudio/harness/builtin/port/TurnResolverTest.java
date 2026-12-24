package fun.fengwk.kkstudio.harness.builtin.port;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;

import java.util.List;

/** TurnResolver public contract：sealed result surface 与严格 value validation。 */
class TurnResolverTest {

  @Test
  void resultIsSealedWithExactlyTheFourTurnOutcomes() {
    List<Class<?>> permitted = List.of(TurnResolver.Result.class.getPermittedSubclasses());
    assertEquals(4, permitted.size());
    assertTrue(permitted.contains(TurnResolver.Resolved.class));
    assertTrue(permitted.contains(TurnResolver.CompactionResolved.class));
    assertTrue(permitted.contains(TurnResolver.CompactionRequired.class));
    assertTrue(permitted.contains(TurnResolver.Rejected.class));
  }

  @Test
  void resolvedRequiresSpec() {
    TurnResolver.Resolved resolved = new TurnResolver.Resolved(PortTestData.modelRequest());
    assertEquals(PortTestData.modelRequest(), resolved.spec());
    assertThrows(NullPointerException.class, () -> new TurnResolver.Resolved(null));
  }

  @Test
  void rejectedRequiresAnAssistantError() {
    TurnResolver.Rejected rejected =
        new TurnResolver.Rejected(new AssistantError("PLANNING_FAILED", "agent not found"));
    assertEquals("PLANNING_FAILED", rejected.error().code());
    assertThrows(NullPointerException.class, () -> new TurnResolver.Rejected(null));
  }

  @Test
  void resolveIsASynchronousNoSideEffectContractMethod() {
    TurnResolver resolver =
        (threadId, rootSessionId, path, preparation, preparationJson) ->
            new TurnResolver.Rejected(new AssistantError("PLANNING_FAILED", "rejected"));
    TurnResolver.Result result = resolver.resolve(id(1L), id(2L), null, null, null);
    assertTrue(result instanceof TurnResolver.Rejected);
    assertEquals("rejected", ((TurnResolver.Rejected) result).error().message());
  }

  @Test
  void modelRequestSpecStaysFrozenInTheResult() {
    ModelRequestSpec spec = PortTestData.modelRequest();
    TurnResolver.Resolved resolved = new TurnResolver.Resolved(spec);
    assertEquals(spec, resolved.spec());
  }
}
