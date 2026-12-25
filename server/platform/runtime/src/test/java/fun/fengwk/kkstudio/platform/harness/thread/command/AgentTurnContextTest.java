package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@link AgentTurnContext} 只冻结 Builtin 实际消费的目录事实，构造期拒绝残缺快照。 */
class AgentTurnContextTest {

  @Test
  void rejectsMissingFactsAndCopiesCollections() {
    CurrentEnvironmentContext environment = CurrentEnvironmentContext.none();
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentTurnContext(
                null,
                List.of(),
                List.of(),
                environment,
                List.of(),
                List.of(),
                Map.of("system", "instruction")));
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentTurnContext(
                agent(),
                null,
                List.of(),
                environment,
                List.of(),
                List.of(),
                Map.of("system", "instruction")));
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentTurnContext(
                agent(),
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                Map.of("system", "instruction")));

    SubagentBinding subagent = new SubagentBinding("helper", "Assists with delegated work");
    List<SubagentBinding> subagents = new ArrayList<>(List.of(subagent));
    AgentTurnContext context =
        new AgentTurnContext(
            agent(),
            List.of(),
            List.of(),
            environment,
            subagents,
            new ArrayList<>(),
            Map.of("system", "instruction"));
    subagents.clear();
    assertThrows(UnsupportedOperationException.class, () -> context.subagentBindings().clear());

    assertEquals(List.of(subagent), context.subagentBindings());
    assertEquals(List.of(), context.toolBindings());
    assertEquals(Map.of("system", "instruction"), context.systemSections());
    assertEquals("assistant", context.agent().name());
  }

  private static Agent agent() {
    return Agent.builder().name("assistant").build();
  }
}
