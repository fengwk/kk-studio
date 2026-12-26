package fun.fengwk.kkstudio.platform.pluginhost.service;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;

import java.util.Objects;
import java.util.UUID;

/** 按 pluginId 装配 scoped {@link PluginContext}：凭据访问只看得到本插件。 */
public final class PluginContextFactory {

  private final PluginCredentialStore credentialStore;
  private final PluginResourceGateway resourceGateway;

  public PluginContextFactory(
      PluginCredentialStore credentialStore, PluginResourceGateway resourceGateway) {
    this.credentialStore = Objects.requireNonNull(credentialStore, "credentialStore");
    this.resourceGateway = Objects.requireNonNull(resourceGateway, "resourceGateway");
  }

  public PluginContext create(UUID ownerUserId, Plugin plugin, PluginConfig config) {
    return create(credentialStore.scope(ownerUserId, plugin, config));
  }

  /** 使用指定凭据访问装配上下文（保存前校验配置时传入候选凭据）。 */
  public PluginContext create(PluginCredentialAccess credentialAccess) {
    return new PluginContext(credentialAccess, resourceGateway);
  }
}
