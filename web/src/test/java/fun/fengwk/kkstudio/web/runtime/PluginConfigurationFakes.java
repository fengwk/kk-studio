package fun.fengwk.kkstudio.web.runtime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.Arrays;
import java.util.UUID;

/** 不接触数据库的组合根测试使用的插件配置仓储替身：每个给定 Plugin 一行 revision 1 的空配置（由 schema 补齐默认值）。 */
final class PluginConfigurationFakes {

  private PluginConfigurationFakes() {}

  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  static PluginConfigurationRepository repository(String... pluginIds) {
    PluginConfigurationRepository repository = mock(PluginConfigurationRepository.class);
    when(repository.findAll(any(UUID.class)))
        .thenReturn(
            Arrays.stream(pluginIds)
                .map(pluginId -> new PluginConfigurationRow(OWNER_USER_ID, pluginId, 1L, "{}"))
                .toList());
    return repository;
  }
}
