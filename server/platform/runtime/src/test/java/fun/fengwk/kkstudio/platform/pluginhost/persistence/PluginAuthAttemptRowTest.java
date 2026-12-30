package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;

import java.util.UUID;

class PluginAuthAttemptRowTest {

  @Test
  void attemptDiagnosticsDoNotRevealServerOnlyMaterial() {
    var row =
        new PluginAuthAttemptRow(
            UUID.randomUUID(),
            "plugin",
            "nonce",
            "claim",
            3,
            "CN",
            "hidden-state",
            "hidden-verifier",
            null);
    assertEquals(PluginAuthStatus.PROCESSING, row.status());
    for (String sensitive : new String[] {"nonce", "claim", "hidden-state", "hidden-verifier"}) {
      assertFalse(row.toString().contains(sensitive));
    }
  }
}
