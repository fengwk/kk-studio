package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** {@code POST /api/me/config-sync/import} 响应：实际写入的条目与明确跳过的条目。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConfigSyncImportResultDTO {

  private List<ConfigSyncRef> imported;

  private List<ConfigSyncSkipped> skipped;

  private List<ConfigSyncRef> credentialsRequired;
}
