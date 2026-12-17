package fun.fengwk.kkstudio.platform.configsync;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSystemSettingsImportResultDTO;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Standalone administrator import/export for safe system settings, separate from personal assets.
 */
@AllArgsConstructor
@Service
public class ConfigSyncSystemSettingsSync {

  private static final String RESOURCE = "system_settings";

  private final ConfigSyncYaml yaml;
  private final SystemSettingsCodec codec;
  private final SystemSettingsRepository repository;
  private final SystemSettingsService service;

  @Transactional(readOnly = true)
  public ConfigSyncExportDTO exportYaml() {
    SystemSettingsRepository.SystemSettingsRecord record = repository.get();
    if (record == null) {
      throw DomainException.notFound(RESOURCE, "system settings row is missing");
    }
    SystemSettingsSectionsDTO sections =
        codec.toSections(record.settings(), new SystemSettingsSectionsDTO());
    Map<String, Object> settings = yaml.toMap(sections, "settings");
    settings.remove("backendNetwork");
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("format", ConfigSyncSettingsEntries.FORMAT);
    document.put("settings", settings);
    return new ConfigSyncExportDTO(yaml.dump(document));
  }

  @Transactional
  public ConfigSyncSystemSettingsImportResultDTO importYaml(String yamlText) {
    ConfigSyncSettingsEntries entries = new ConfigSyncSettingsEntries(yaml);
    SystemSettingsSectionsDTO sections = entries.parseSettings(yamlText);
    var live = service.get();
    SystemSettingsUpdateDTO update = new SystemSettingsUpdateDTO();
    update.setTool(sections.getTool());
    update.setAiRuntime(sections.getAiRuntime());
    update.setEnvironment(sections.getEnvironment());
    update.setBackendNetwork(live.getBackendNetwork());
    update.setStorageMedia(sections.getStorageMedia());
    update.setMux(sections.getMux());
    update.setAdvanced(sections.getAdvanced());
    update.setExpectedVersion(live.getVersion());
    return new ConfigSyncSystemSettingsImportResultDTO(service.update(update).getVersion());
  }
}
