package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** PluginCredentialMaterial 锁定认证策略种类与区域/生命周期组合、usable 约束与 secret 去敏输出。 */
class PluginCredentialMaterialTest {

  private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T00:00:00Z");
  private static final Instant NEXT_REFRESH_AT = Instant.parse("2029-12-31T00:00:00Z");

  private static PluginCredentialMaterial material(String region, String payloadJson) {
    return new PluginCredentialMaterial(
        PluginCredentialKind.INTERACTIVE, region, EXPIRES_AT, NEXT_REFRESH_AT, payloadJson);
  }

  @Test
  void acceptsOpaqueObjectPayload() {
    String payloadJson = "{\"accessToken\":\"secret\"}";

    PluginCredentialMaterial material = material("CN", payloadJson);

    assertEquals(PluginCredentialKind.INTERACTIVE, material.kind());
    assertEquals("CN", material.region());
    assertEquals(EXPIRES_AT, material.expiresAt());
    assertEquals(NEXT_REFRESH_AT, material.nextRefreshAt());
    assertEquals(payloadJson, material.payloadJson());
  }

  @Test
  void toStringRedactsSecretPayload() {
    String text = material("CN", "{\"accessToken\":\"secret\"}").toString();

    assertTrue(text.contains("<redacted>"));
    assertFalse(text.contains("secret"));
  }

  @Test
  void rejectsBlankOrPaddedRegion() {
    assertThrows(IllegalArgumentException.class, () -> material("", "{}"));
    assertThrows(IllegalArgumentException.class, () -> material(" CN ", "{}"));
  }

  /** 静态密钥形态由显式 kind 决定，不带 region/过期/刷新，interactive() 为 false。 */
  @Test
  void staticKeyMaterialHasNoRouteMetadata() {
    PluginCredentialMaterial material =
        new PluginCredentialMaterial(
            PluginCredentialKind.STATIC_KEY, null, null, null, "{\"apiKey\":\"k\"}");

    assertEquals(PluginCredentialKind.STATIC_KEY, material.kind());
    assertNull(material.region());
    assertNull(material.expiresAt());
    assertNull(material.nextRefreshAt());
    assertFalse(material.interactive());
    assertTrue(material("CN", "{}").interactive());
  }

  /** 种类与生命周期组合必须严格匹配：静态密钥不能携带时限或区域，交互凭据只有已调度刷新才要求过期时刻。 */
  @Test
  void rejectsMixedKindAndRouteMetadata() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialMaterial(PluginCredentialKind.STATIC_KEY, "CN", null, null, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialMaterial(
                PluginCredentialKind.STATIC_KEY, null, EXPIRES_AT, null, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE, "CN", null, NEXT_REFRESH_AT, "{}"));
    assertTrue(
        new PluginCredentialMaterial(PluginCredentialKind.INTERACTIVE, null, EXPIRES_AT, null, "{}")
            .usable(
                new PluginAuthSpec.Interactive(List.of(), mock(AuthProvider.class)),
                null,
                EXPIRES_AT.minusSeconds(1)));
    assertThrows(
        NullPointerException.class,
        () -> new PluginCredentialMaterial(null, "CN", EXPIRES_AT, NEXT_REFRESH_AT, "{}"));
  }

  @Test
  void rejectsBlankOrNonObjectPayload() {
    assertThrows(IllegalArgumentException.class, () -> material("CN", " "));
    assertThrows(IllegalArgumentException.class, () -> material("CN", "[1,2,3]"));
    assertThrows(IllegalArgumentException.class, () -> material("CN", "{not json"));
  }

  @Test
  void manualLoginWithoutRegionsRequiresNullExpectedRegion() {
    PluginAuthSpec.Interactive manual =
        new PluginAuthSpec.Interactive(List.of(), mock(AuthProvider.class));
    PluginCredentialMaterial material =
        new PluginCredentialMaterial(
            PluginCredentialKind.INTERACTIVE, null, EXPIRES_AT, null, "{}");
    Instant now = EXPIRES_AT.minusSeconds(1);
    assertTrue(material.usable(manual, null, now));
    assertFalse(material.usable(manual, "CN", now));
  }

  @Test
  void usableChecksPolicyKindRegionCandidatesAndLifetime() {
    Instant now = EXPIRES_AT.minusSeconds(3600);
    PluginAuthSpec.Interactive deepLink =
        new PluginAuthSpec.Interactive(List.of("CN", "US"), mock(AuthProvider.class));
    PluginCredentialMaterial valid =
        new PluginCredentialMaterial(
            PluginCredentialKind.INTERACTIVE,
            "CN",
            now.plusSeconds(1800),
            now.plusSeconds(600),
            "{\"token\":\"t\"}");

    assertTrue(valid.usable(deepLink, "CN", now));
    assertTrue(
        new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE, "CN", now.plusSeconds(1800), now, "{}")
            .usable(deepLink, "CN", now));
    assertFalse(valid.usable(deepLink, "US", now));
    assertFalse(
        valid.usable(
            new PluginAuthSpec.Interactive(List.of("US"), mock(AuthProvider.class)), "CN", now));
    assertFalse(valid.usable(new PluginAuthSpec.StaticKey("key", Set.of()), "CN", now));
    assertFalse(
        new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE, "CN", now, now.plusSeconds(60), "{}")
            .usable(deepLink, "CN", now));
    assertFalse(
        new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE,
                "CN",
                now.plusSeconds(1800),
                now.minusSeconds(1),
                "{}")
            .usable(deepLink, "CN", now));
    assertFalse(
        new PluginCredentialMaterial(
                PluginCredentialKind.STATIC_KEY, null, null, null, "{\"apiKey\":\"k\"}")
            .usable(deepLink, "CN", now));
  }

  @Test
  void rejectsPayloadBeyondUtf8ByteLimit() {
    String oversized =
        "{\"a\":\"" + "x".repeat(PluginCredentialMaterial.MAX_PAYLOAD_UTF8_BYTES) + "\"}";
    assertTrue(oversized.getBytes(StandardCharsets.UTF_8).length > 64 * 1024);

    assertThrows(IllegalArgumentException.class, () -> material("CN", oversized));
  }
}
