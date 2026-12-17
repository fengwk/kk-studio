package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.Data;

/** 同步导出响应：不含凭据或绑定身份的 YAML 文本。 */
@Data
public class ConfigSyncExportDTO {

  private String yaml;

  public ConfigSyncExportDTO() {}

  public ConfigSyncExportDTO(String yaml) {
    this.yaml = yaml;
  }
}
