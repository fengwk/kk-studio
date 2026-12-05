package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 导入预览：将新增、冲突与跳过的条目；不含配置值，不冻结目标状态。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConfigSyncImportCheckDTO {

  private List<ConfigSyncRef> created;

  private List<ConfigSyncRef> conflicts;

  private List<ConfigSyncSkipped> skipped;

  private List<ConfigSyncRef> credentialsRequired;
}
