package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

/** 凭据策略只由安装期认证声明推导；不持有凭据的声明不得得到任何策略。 */
class PluginCredentialKindTest {

  @Test
  void derivesTheKindFromTheAuthenticationSpec() {
    assertEquals(
        PluginCredentialKind.STATIC_KEY,
        PluginCredentialKind.from(new PluginAuthSpec.StaticKey("apiKey", Set.of())));
    assertEquals(
        PluginCredentialKind.INTERACTIVE,
        PluginCredentialKind.from(
            new PluginAuthSpec.Interactive(List.of("CN"), mock(AuthProvider.class))));
  }

  @Test
  void rejectsSpecsThatNeverIssueCredentials() {
    assertThrows(
        IllegalArgumentException.class, () -> PluginCredentialKind.from(new PluginAuthSpec.None()));
    assertThrows(NullPointerException.class, () -> PluginCredentialKind.from(null));
  }
}
