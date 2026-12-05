package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** {@code plugin_configuration} 存取：每个所有者的每个已安装 Plugin 一行当前普通配置。 */
@Repository
public class PluginConfigurationRepository {

  private static final String COLUMNS = "owner_user_id, plugin_id, version, values_json";
  private static final RowMapper<PluginConfigurationRow> ROW_MAPPER =
      (rs, row) ->
          new PluginConfigurationRow(
              rs.getObject("owner_user_id", UUID.class),
              rs.getString("plugin_id"),
              rs.getLong("version"),
              rs.getString("values_json"));

  private final JdbcClient jdbc;

  public PluginConfigurationRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** Owners to check when deleting an Agent from the current global Agent catalog. */
  public List<UUID> configuredOwners() {
    return jdbc.sql("select distinct owner_user_id from plugin_configuration")
        .query(UUID.class)
        .list();
  }

  public List<PluginConfigurationRow> findAll(UUID ownerUserId) {
    return jdbc.sql(
            "select " + COLUMNS + " from plugin_configuration where owner_user_id = :ownerUserId")
        .param("ownerUserId", ownerUserId)
        .query(ROW_MAPPER)
        .list();
  }

  public Optional<PluginConfigurationRow> find(UUID ownerUserId, String pluginId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from plugin_configuration where owner_user_id = :ownerUserId and plugin_id = :pluginId")
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .query(ROW_MAPPER)
        .optional();
  }

  /** 在当前事务内锁定配置行，串行化该所有者该插件的配置与认证写入。 */
  public Optional<PluginConfigurationRow> lock(UUID ownerUserId, String pluginId) {
    return jdbc.sql(
            "select "
                + COLUMNS
                + " from plugin_configuration where owner_user_id = :ownerUserId"
                + " and plugin_id = :pluginId for update")
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .query(ROW_MAPPER)
        .optional();
  }

  /** 首次写入时初始化本用户的配置行；已有行保持不变。 */
  public void insertIfMissing(UUID ownerUserId, String pluginId, String valuesJson) {
    jdbc.sql(
            "insert into plugin_configuration ("
                + COLUMNS
                + ") values (:ownerUserId, :pluginId, 1, :valuesJson)"
                + " on conflict (owner_user_id, plugin_id) do nothing")
        .param("ownerUserId", ownerUserId)
        .param("pluginId", pluginId)
        .param("valuesJson", valuesJson)
        .update();
  }

  /** 以 version CAS 保存普通配置；未命中返回 false。 */
  public boolean update(
      UUID ownerUserId, String pluginId, long expectedVersion, String valuesJson) {
    return jdbc.sql(
                "update plugin_configuration set values_json = :valuesJson,"
                    + " version = version + 1, updated_at = current_timestamp"
                    + " where owner_user_id = :ownerUserId and plugin_id = :pluginId"
                    + " and version = :expectedVersion")
            .param("valuesJson", valuesJson)
            .param("ownerUserId", ownerUserId)
            .param("pluginId", pluginId)
            .param("expectedVersion", expectedVersion)
            .update()
        == 1;
  }
}
