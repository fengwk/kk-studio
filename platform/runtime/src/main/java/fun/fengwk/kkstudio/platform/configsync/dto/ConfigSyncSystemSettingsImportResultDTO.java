package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Result of administrator system-settings import; no settings values are echoed. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConfigSyncSystemSettingsImportResultDTO {
  private Long version;
}
