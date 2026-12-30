package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;

import java.text.Normalizer;
import java.util.Locale;

/** Configuration references use owner-local business names. */
public final class ConfigSyncRefs {

  private ConfigSyncRefs() {}

  public static ConfigSyncRef ref(ConfigSyncKind kind, String name) {
    return new ConfigSyncRef(kind, name);
  }

  static ConfigSyncRef nameKey(ConfigSyncRef ref) {
    return ref(ref.getKind(), nameKey(ref.getKind(), ref.getName()));
  }

  static String nameKey(ConfigSyncKind kind, String name) {
    if (kind == ConfigSyncKind.AGENTS) {
      int separator = name.indexOf('/');
      return separator < 0
          ? agentNamePart(name)
          : agentNamePart(name.substring(0, separator))
              + "/"
              + agentNamePart(name.substring(separator + 1));
    }
    return kind == ConfigSyncKind.PLUGINS
            || kind == ConfigSyncKind.MCP_SERVERS
            || kind == ConfigSyncKind.SKILL_PACKAGES
        ? name
        : Normalizer.normalize(name, Normalizer.Form.NFKC).trim().toLowerCase(Locale.ROOT);
  }

  private static String agentNamePart(String name) {
    return Normalizer.normalize(name, Normalizer.Form.NFKC)
        .trim()
        .toLowerCase(Locale.ROOT)
        .replace("%", "%25")
        .replace("/", "%2F");
  }

  static String providerKey(String name) {
    return nameKey(ConfigSyncKind.PROVIDERS, name);
  }

  static String modelKey(String name) {
    return nameKey(ConfigSyncKind.MODELS, name);
  }

  public static ConfigSyncRef model(String modelName) {
    return ref(ConfigSyncKind.MODELS, modelName);
  }
}
