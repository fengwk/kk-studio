package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnStore.Binding;

import java.util.UUID;

class LocalNativeBindingTest {

  @Test
  void sessionReuseRequiresEveryBindingDimensionButIgnoresContextHash() {
    Binding previous = binding(-1, "context-a");

    assertTrue(LocalAgentDriver.matches(previous, binding(-1, "context-a")));
    // Context changes require reinjection, not a new native session.
    assertTrue(LocalAgentDriver.matches(previous, binding(-1, "context-b")));
    for (int dimension = 0; dimension < 9; dimension++) {
      assertFalse(LocalAgentDriver.matches(previous, binding(dimension, "context-a")));
    }
  }

  private static Binding binding(int changedDimension, String contextHash) {
    return new Binding(
        id(changedDimension == 0 ? 2 : 1),
        id(changedDimension == 8 ? 11 : 10),
        id(changedDimension == 1 ? 2 : 1),
        id(changedDimension == 2 ? 2 : 1),
        id(changedDimension == 3 ? 2 : 1),
        changedDimension == 4 ? "/other" : "/work",
        changedDimension == 5 ? "other-runtime" : "runtime",
        changedDimension == 6 ? "other-fingerprint" : "fingerprint",
        id(changedDimension == 7 ? 2 : 1),
        "native-session",
        contextHash);
  }

  private static UUID id(long value) {
    return new UUID(0, value);
  }
}
