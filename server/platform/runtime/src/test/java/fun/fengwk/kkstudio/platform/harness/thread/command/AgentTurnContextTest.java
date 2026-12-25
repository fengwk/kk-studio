package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** {@link AgentTurnContext} 只冻结 Builtin 实际消费的目录事实，构造期拒绝残缺快照。 */
class AgentTurnContextTest {

  @Test
  void rejectsMissingFactsAndCopiesCollections() {
    assertThrows(
        NullPointerException.class,
        () -> new AgentTurnContext(null, List.of(), Map.of("system", "instruction")));
    assertThrows(
        NullPointerException.class,
        () ->
            new AgentTurnContext(
                List.of(new SubagentBinding("helper", "Assists")), null, Map.of("system", "i")));
    assertThrows(
        NullPointerException.class, () -> new AgentTurnContext(List.of(), List.of(), null));

    SubagentBinding subagent = new SubagentBinding("helper", "Assists with delegated work");
    List<SubagentBinding> subagents = new ArrayList<>(List.of(subagent));
    List<ToolBinding> tools = new ArrayList<>();
    Map<String, String> sections = new HashMap<>(Map.of("system", "instruction"));
    AgentTurnContext context = new AgentTurnContext(subagents, tools, sections);
    subagents.clear();
    sections.put("extra", "x");
    assertThrows(UnsupportedOperationException.class, () -> context.subagentBindings().clear());
    assertThrows(UnsupportedOperationException.class, () -> context.toolBindings().add(null));
    assertThrows(UnsupportedOperationException.class, () -> context.systemSections().put("k", "v"));

    assertEquals(List.of(subagent), context.subagentBindings());
    assertEquals(List.of(), context.toolBindings());
    assertEquals(Map.of("system", "instruction"), context.systemSections());
  }
}
