package fun.fengwk.kkstudio.platform.pluginhost.dto;

import lombok.Data;

/** 单个已声明秘密字段的安全投影：只有说明与「是否已录入」布尔，绝无原文或长度。 */
@Data
public class PluginSecretProjectionDTO {

  /** schema 声明的字段说明。 */
  private String description;

  /** 该字段当前是否已录入秘密。 */
  private boolean configured;
}
