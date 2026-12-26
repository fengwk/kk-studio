package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.Data;

/** 导入时被明确跳过的条目，或仍会导入的 Agent 所缺的技能：kind 是所属配置集合，reason 不含任何配置值或凭据。 */
@Data
public class ConfigSyncSkipped {

  private ConfigSyncKind kind;

  private String name;

  private String reason;

  public ConfigSyncSkipped(ConfigSyncKind kind, String name, String reason) {
    this.kind = kind;
    this.name = name;
    this.reason = reason;
  }
}
