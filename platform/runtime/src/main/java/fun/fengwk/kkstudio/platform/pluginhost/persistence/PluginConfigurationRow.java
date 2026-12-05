package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import java.util.UUID;

/** 一个已安装 Plugin 的当前普通配置行。 */
public record PluginConfigurationRow(
    UUID ownerUserId, String pluginId, long version, String valuesJson) {}
