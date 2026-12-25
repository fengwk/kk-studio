package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

/** PluginCredentialSnapshot 只有两种形态，且输出时不泄露载荷。 */
class PluginCredentialSnapshotTest {

  private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T00:00:00Z");

  @Test
  void interactiveSnapshotCarriesRegionAndExpiry() {
    var interactive =
        new PluginCredentialSnapshot(UUID.randomUUID(), "p", "CN", EXPIRES_AT, 3, "{}");
    assertEquals("CN", interactive.region());
    assertEquals(EXPIRES_AT, interactive.expiresAt());
    var staticCredential =
        new PluginCredentialSnapshot(UUID.randomUUID(), "p", null, null, 0, "{}");
    assertNull(staticCredential.region());
    assertNull(staticCredential.expiresAt());
  }

  @Test
  void toStringRedactsPayload() {
    String text =
        new PluginCredentialSnapshot(UUID.randomUUID(), "p", "CN", EXPIRES_AT, 3, "{\"secret\":1}")
            .toString();

    assertTrue(text.contains("<redacted>"));
    assertFalse(text.contains("secret"));
  }

  @Test
  void rejectsMissingFieldsNegativeVersionAndMixedRouteMetadata() {
    assertThrows(
        NullPointerException.class,
        () -> new PluginCredentialSnapshot(null, "p", null, null, 0, "{}"));
    assertThrows(
        NullPointerException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), null, null, null, 0, "{}"));
    assertThrows(
        NullPointerException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), "p", null, null, 0, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), "p", null, null, -1, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), "p", "CN", null, 0, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), "p", null, EXPIRES_AT, 0, "{}"));
  }
}
