package fun.fengwk.kkstudio.harness.runtime.entry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

class BranchSettingsTest {

  private static final ExecutionSelection EXECUTION = new ExecutionSelection("local", "{}");

  @Test
  void containsOnlyAgentAndExecutionSettings() {
    BranchSettings settings = new BranchSettings("coding", EXECUTION);
    assertEquals("coding", settings.agentName());
    assertEquals(EXECUTION, settings.execution());
    assertEquals(
        List.of("agentName", "execution"),
        Arrays.stream(BranchSettings.class.getRecordComponents())
            .map(RecordComponent::getName)
            .toList());
  }

  @Test
  void copiesOnlyTheRequestedSetting() {
    BranchSettings base = new BranchSettings("coding", EXECUTION);
    assertEquals(new BranchSettings("reviewer", EXECUTION), base.withAgentName("reviewer"));
    ExecutionSelection replacement = new ExecutionSelection("remote", "{}");
    assertEquals(new BranchSettings("coding", replacement), base.withExecution(replacement));
  }

  @Test
  void validatesAgentAndExecution() {
    assertThrows(IllegalArgumentException.class, () -> new BranchSettings(" ", EXECUTION));
    assertThrows(NullPointerException.class, () -> new BranchSettings("coding", null));
    assertEquals("coding", new BranchSettings("coding", EXECUTION).agentName());
  }
}
