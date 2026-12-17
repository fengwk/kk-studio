package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** {@code POST /api/me/config-sync/import} 请求体：待导入的 YAML 文本；服务端不记录其内容。 */
@Data
public class ConfigSyncImportRequestDTO {

  private String yaml;

  /** 只有用户明确接受跳过项时才允许部分导入，缺省为 false。 */
  private @Nullable Boolean allowPartial;

  /** 同名资产不覆盖；必须确认当前全部冲突后才会仅导入新增项。 */
  private @Nullable Boolean keepExisting;

  private @Nullable List<ConfigSyncRef> confirmedConflicts;
}
