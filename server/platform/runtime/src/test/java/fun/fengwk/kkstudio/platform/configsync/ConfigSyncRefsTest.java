package fun.fengwk.kkstudio.platform.configsync;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;

class ConfigSyncRefsTest {
  @Test
  void agentKeysNormalizeEachNamespaceWithoutCollapsingBoundaries() {
    assertThat(key("Archlinux/ＰＩ")).isEqualTo(key("archlinux/pi"));
    assertThat(key("pi")).isNotEqualTo(key("archlinux/pi"));
    assertThat(key("archlinux/pi")).isNotEqualTo(key("mi-ubuntu/pi"));
    assertThat(key("a／b")).isNotEqualTo(key("a/b"));
    assertThat(key("a%2Fb")).isNotEqualTo(key("a／b"));
  }

  private static String key(String key) {
    return ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, key);
  }
}
