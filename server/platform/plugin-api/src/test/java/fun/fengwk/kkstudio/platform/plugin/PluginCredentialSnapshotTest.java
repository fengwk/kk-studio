package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

/** PluginCredentialSnapshot 形态由显式 kind 决定且输出时不泄露载荷。 */
class PluginCredentialSnapshotTest {

  private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T00:00:00Z");

  @Test
  void interactiveSnapshotCarriesKindRegionAndExpiry() {
    var interactive =
        new PluginCredentialSnapshot(
            UUID.randomUUID(), "p", PluginCredentialKind.DEEP_LINK, "CN", EXPIRES_AT, 3, "{}");
    assertEquals(PluginCredentialKind.DEEP_LINK, interactive.kind());
    assertEquals("CN", interactive.region());
    assertEquals(EXPIRES_AT, interactive.expiresAt());
    var staticCredential =
        new PluginCredentialSnapshot(
            UUID.randomUUID(), "p", PluginCredentialKind.STATIC_KEY, null, null, 0, "{}");
    assertEquals(PluginCredentialKind.STATIC_KEY, staticCredential.kind());
    assertNull(staticCredential.region());
    assertNull(staticCredential.expiresAt());
  }

  @Test
  void toStringRedactsPayload() {
    String text =
        new PluginCredentialSnapshot(
                UUID.randomUUID(),
                "p",
                PluginCredentialKind.DEEP_LINK,
                "CN",
                EXPIRES_AT,
                3,
                "{\"secret\":1}")
            .toString();

    assertTrue(text.contains("<redacted>"));
    assertFalse(text.contains("secret"));
  }

  @Test
  void rejectsMissingFieldsNegativeVersionAndMismatchedKindShape() {
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginCredentialSnapshot(
                null, "p", PluginCredentialKind.STATIC_KEY, null, null, 0, "{}"));
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(), null, PluginCredentialKind.STATIC_KEY, null, null, 0, "{}"));
    assertThrows(
        NullPointerException.class,
        () -> new PluginCredentialSnapshot(UUID.randomUUID(), "p", null, null, null, 0, "{}"));
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(), "p", PluginCredentialKind.STATIC_KEY, null, null, 0, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(), "p", PluginCredentialKind.STATIC_KEY, null, null, -1, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(), "p", PluginCredentialKind.DEEP_LINK, "CN", null, 0, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(),
                "p",
                PluginCredentialKind.STATIC_KEY,
                null,
                EXPIRES_AT,
                0,
                "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialSnapshot(
                UUID.randomUUID(),
                "p",
                PluginCredentialKind.STATIC_KEY,
                "CN",
                EXPIRES_AT,
                0,
                "{}"));
  }
}
