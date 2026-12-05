package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;

import java.util.Map;
import java.util.Set;

/** Strict parser for the standalone administrator system-settings document. */
final class ConfigSyncSettingsEntries {

  static final String FORMAT = "kk-studio-system-settings-v1";
  private static final String RESOURCE = "config_sync";
  private static final Set<String> ROOT_KEYS = Set.of("format", "settings");

  private final ConfigSyncYaml yaml;

  ConfigSyncSettingsEntries(ConfigSyncYaml yaml) {
    this.yaml = yaml;
  }

  SystemSettingsSectionsDTO parseSettings(String yamlText) {
    Map<String, Object> document = yaml.parse(yamlText);
    if (!FORMAT.equals(document.get("format")) || !ROOT_KEYS.containsAll(document.keySet())) {
      throw DomainException.validation(
          RESOURCE, "unsupported system settings format; export kk-studio-system-settings-v1");
    }
    Object rawSettings = document.get("settings");
    if (!(rawSettings instanceof Map<?, ?> raw)) {
      throw DomainException.validation(RESOURCE, "system settings must be an object");
    }
    if (raw.containsKey("backendNetwork")) {
      throw DomainException.validation(
          RESOURCE, "system settings document contains protected outbound settings");
    }
    return yaml.convert(rawSettings, SystemSettingsSectionsDTO.class, "settings");
  }
}
