package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.Interactive;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.None;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec.StaticKey;

import java.util.List;
import java.util.Set;

/** 封闭的认证声明三态：region 候选校验由 Interactive 承接，三态与交互式 authHandler 必须一致。 */
class PluginAuthSpecTest {

  private static final AuthProvider HANDLER =
      new AuthProvider() {
        @Override
        public String startLogin(String region, String state, String verifier) {
          return "https://example.invalid/login";
        }

        @Override
        public String validateCallback(String region, String callbackUrl) {
          return null;
        }

        @Override
        public PluginCredentialMaterial completeLogin(
            String region, String callbackUrl, String verifier) {
          throw new UnsupportedOperationException();
        }
      };

  @Test
  void deepLinkFreezesRegionsAndMatchesCaseSensitively() {
    Interactive deepLink = new Interactive(List.of("CN", "en"), HANDLER);

    assertEquals(List.of("CN", "en"), deepLink.regions());
    assertTrue(deepLink.acceptsRegion("CN"));
    assertTrue(deepLink.acceptsRegion("en"));
    assertFalse(deepLink.acceptsRegion("cn"));
    assertFalse(deepLink.acceptsRegion(null));
    assertFalse(deepLink.acceptsRegion("other"));
  }

  @Test
  void interactiveRejectsIllegalRegionCandidates() {
    assertThrows(NullPointerException.class, () -> new Interactive(null, HANDLER));
    assertThrows(IllegalArgumentException.class, () -> new Interactive(List.of("CN CN"), HANDLER));
    assertThrows(
        IllegalArgumentException.class, () -> new Interactive(List.of("CN", "CN"), HANDLER));
    assertThrows(IllegalArgumentException.class, () -> new Interactive(List.of(" "), HANDLER));
    assertThrows(IllegalArgumentException.class, () -> new Interactive(List.of("CN "), HANDLER));
    assertThrows(
        IllegalArgumentException.class, () -> new Interactive(List.of("r".repeat(65)), HANDLER));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Interactive(
                List.of("r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9"), HANDLER));
  }

  @Test
  void staticKeyRequiresAFieldNameShape() {
    StaticKey staticKey = new StaticKey("apiKey", Set.of());
    assertEquals("apiKey", staticKey.secretField());
    assertTrue(staticKey.contextFields().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> new StaticKey(null, Set.of()));
    assertThrows(IllegalArgumentException.class, () -> new StaticKey("", Set.of()));
    assertThrows(IllegalArgumentException.class, () -> new StaticKey("1bad", Set.of()));
    assertThrows(IllegalArgumentException.class, () -> new StaticKey("has space", Set.of()));
  }

  /** 只有 StaticKey 声明 contextFields：None/Interactive 的目标由固定协议控制，因此必须为空。 */
  @Test
  void contextFieldsAreDeclaredOnlyByStaticKey() {
    StaticKey staticKey = new StaticKey("apiKey", Set.of("region", "projectId"));
    assertEquals(Set.of("region", "projectId"), staticKey.contextFields());
    assertTrue(new None().contextFields().isEmpty());
    assertTrue(new Interactive(List.of("CN"), HANDLER).contextFields().isEmpty());

    assertThrows(NullPointerException.class, () -> new StaticKey("apiKey", null));
    assertThrows(IllegalArgumentException.class, () -> new StaticKey("apiKey", Set.of("1bad")));
    assertThrows(
        IllegalArgumentException.class, () -> new StaticKey("apiKey", Set.of("has space")));
  }

  @Test
  void interactiveRequiresProviderAndAllowsNoRegion() {
    Interactive interactive = new Interactive(List.of(), HANDLER);
    assertTrue(interactive.acceptsRegion(null));
    assertFalse(interactive.acceptsRegion("CN"));
    assertThrows(NullPointerException.class, () -> new Interactive(List.of(), null));
  }
}
