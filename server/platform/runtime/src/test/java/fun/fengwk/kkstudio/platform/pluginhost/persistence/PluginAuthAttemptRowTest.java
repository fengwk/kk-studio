package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.UUID;

/** 认证 attempt 只能处于待认领或已认领之一，且摘要不得进入日志文本。 */
class PluginAuthAttemptRowTest {

  private static final UUID OWNER = new UUID(0, 1);

  @Test
  void requiresExactlyOneOfNonceAndClaim() {
    assertEquals(
        "nonce", PluginAuthAttemptRow.challenge(OWNER, "plugin", "nonce", 3, "CN").nonceHash());
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginAuthAttemptRow(OWNER, "plugin", null, null, 3, "CN"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginAuthAttemptRow(OWNER, "plugin", "nonce", "claim", 3, "CN"));
  }

  @Test
  void textFormNeverExposesDigests() {
    String pending = PluginAuthAttemptRow.challenge(OWNER, "plugin", "nonce", 3, "CN").toString();
    String claimed = new PluginAuthAttemptRow(OWNER, "plugin", null, "claim", 3, "CN").toString();

    assertEquals("PluginAuthAttemptRow[pluginId=plugin, configVersion=3, region=CN]", pending);
    assertFalse(claimed.contains("claim"));
  }
}
