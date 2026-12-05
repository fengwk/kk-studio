package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.Data;

/** Request body for administrator system-settings import. */
@Data
public class ConfigSyncSystemSettingsImportRequestDTO {
  private String yaml;
}
