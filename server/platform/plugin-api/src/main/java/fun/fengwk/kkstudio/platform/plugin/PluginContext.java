package fun.fengwk.kkstudio.platform.plugin;

import java.util.Objects;

/**
 * @param credentialAccess 当前用户和插件的凭据访问
 * @param resourceGateway 会话资源解析和远端媒体暂存
 */
public record PluginContext(
    PluginCredentialAccess credentialAccess, PluginResourceGateway resourceGateway) {

  public PluginContext {
    Objects.requireNonNull(credentialAccess, "credentialAccess");
    Objects.requireNonNull(resourceGateway, "resourceGateway");
  }
}
