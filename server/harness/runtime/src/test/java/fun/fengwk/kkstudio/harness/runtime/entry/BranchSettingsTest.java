package fun.fengwk.kkstudio.harness.runtime.entry;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.util.UUID;

class BranchSettingsTest {

  private static final UUID AGENT_ID = new UUID(0L, 0xc0d1L);
  private static final ExecutionSelection EXECUTION = new ExecutionSelection("local", "{}");

  @Test
  void acceptsNullExecutionAndRejectsNullAgent() {
    assertNull(new BranchSettings(AGENT_ID, null).execution());
    assertThrows(NullPointerException.class, () -> new BranchSettings(null, EXECUTION));
  }
}
