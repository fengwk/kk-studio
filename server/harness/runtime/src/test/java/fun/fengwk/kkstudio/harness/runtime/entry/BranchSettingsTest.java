package fun.fengwk.kkstudio.harness.runtime.entry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

class BranchSettingsTest {

  private static final UUID AGENT_ID = new UUID(0L, 0xc0d1L);
  private static final ExecutionSelection EXECUTION = new ExecutionSelection("local", "{}");

  @Test
  void containsOnlyAgentAndExecutionSettings() {
    BranchSettings settings = new BranchSettings(AGENT_ID, EXECUTION);
    assertEquals(AGENT_ID, settings.agentId());
    assertEquals(EXECUTION, settings.execution());
    assertEquals(
        List.of("agentId", "execution"),
        Arrays.stream(BranchSettings.class.getRecordComponents())
            .map(RecordComponent::getName)
            .toList());
  }

  @Test
  void copiesExecutionSelection() {
    BranchSettings base = new BranchSettings(AGENT_ID, EXECUTION);
    ExecutionSelection replacement = new ExecutionSelection("remote", "{}");
    assertEquals(new BranchSettings(AGENT_ID, replacement), base.withExecution(replacement));
  }

  @Test
  void acceptsNullExecutionAndRejectsNullAgent() {
    assertNull(new BranchSettings(AGENT_ID, null).execution());
    assertThrows(NullPointerException.class, () -> new BranchSettings(null, EXECUTION));
  }
}
