package fun.fengwk.kkstudio.platform.configsync.dto;

import lombok.Data;

/**
 * 单个配置条目的稳定身份：{@code kind + name}。
 *
 * <p>name 是当前用户命名空间中的业务名称，Plugin 使用安装身份 {@code pluginId}。引用不携带配置值或凭据。
 */
@Data
public class ConfigSyncRef {

  private ConfigSyncKind kind;

  private String name;

  public ConfigSyncRef() {}

  public ConfigSyncRef(ConfigSyncKind kind, String name) {
    this.kind = kind;
    this.name = name;
  }
}
