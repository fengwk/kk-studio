package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.RESOURCE;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.reportUnknownConfig;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.requireObject;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncEntrySupport.skipUnknown;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.EnvironmentSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;

import java.util.ArrayList;
import java.util.List;

/** Environment 条目的读取与预校验。 */
final class ConfigSyncPlatformEntries {

  private final ConfigSyncYaml yaml;

  ConfigSyncPlatformEntries(ConfigSyncYaml yaml) {
    this.yaml = yaml;
  }

  EnvironmentSpec parseEnvironment(
      ConfigSyncEntry entry, List<ConfigSyncSkipped> skipped, List<String> declared) {
    String name = entry.reqName("name");
    declared.add(name);
    if (entry.contains("installConfig") || entry.contains("operatingSystem")) {
      throw DomainException.validation(
          RESOURCE,
          "environment entry uses removed installConfig/operatingSystem; use daemonConfig");
    }
    String tokenHash = entry.reqString("registrationTokenHash");
    String note = entry.optString("note");
    Object configNode = requireObject(entry, "daemonConfig");
    List<String> removed = new ArrayList<>();
    Object cleanedConfig =
        yaml.removeUnknownProperties(
            DaemonConfigDTO.class, configNode, entry.path() + ".daemonConfig", removed);
    DaemonConfigDTO config =
        yaml.convert(cleanedConfig, DaemonConfigDTO.class, entry.path() + ".daemonConfig");
    EnvironmentService.validateName(name);
    EnvironmentService.validateRegistrationTokenHash(tokenHash);
    note = EnvironmentService.validateNote(note);
    config = EnvironmentService.validateDaemonConfig(config);
    if (skipUnknown(entry, ConfigSyncKind.ENVIRONMENTS, name, skipped)) {
      return null;
    }
    if (reportUnknownConfig(removed, ConfigSyncKind.ENVIRONMENTS, name, skipped)) {
      return null;
    }
    return new EnvironmentSpec(name, note, tokenHash, config);
  }
}
