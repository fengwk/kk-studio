package fun.fengwk.kkstudio.work;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code durable_work} 的集中只读契约：供业务与环境适配器查询路由关联与批量到期时刻，而不在业务 SQL 中直接读取本表。
 *
 * <p>所有查询只读、不加锁；有外层事务时加入调用方事务快照。
 */
public final class DurableWorkQueries {

  private final JdbcClient jdbc;

  public DurableWorkQueries(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** 跨全部 target type 判断是否存在以 {@code routeKey} 为路由键的 Work。 */
  public boolean existsByRouteKey(UUID routeKey) {
    return jdbc.sql("select exists (select 1 from durable_work where route_key = :routeKey)")
        .param("routeKey", Objects.requireNonNull(routeKey, "routeKey"))
        .query(Boolean.class)
        .single();
  }

  /** 按目标 ID 批量读取指定 target type 的 {@code available_at}；不存在的目标不出现在返回 Map 中。 */
  public Map<UUID, Instant> findAvailableAts(String targetType, Collection<UUID> targetIds) {
    Objects.requireNonNull(targetType, "targetType");
    List<UUID> ids = List.copyOf(Objects.requireNonNull(targetIds, "targetIds"));
    if (ids.isEmpty()) {
      return Map.of();
    }
    return jdbc
        .sql(
            "select target_id, available_at from durable_work"
                + " where target_kind = :targetType and target_id in (:ids)")
        .param("targetType", targetType)
        .param("ids", ids)
        .query(
            (rs, row) ->
                Map.entry(
                    rs.getObject("target_id", UUID.class),
                    rs.getTimestamp("available_at").toInstant()))
        .list()
        .stream()
        .collect(
            Collectors.collectingAndThen(
                Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue), Map::copyOf));
  }
}
