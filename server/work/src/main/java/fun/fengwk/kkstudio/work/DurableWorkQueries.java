package fun.fengwk.kkstudio.work;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.Objects;

/**
 * {@code durable_work} 的集中只读契约：提供固定到期视图 SQL 片段供业务方在同一 SQL 中 LEFT JOIN，并提供跨类型路由存在性查询。
 *
 * <p>业务方无需自行引用或解析 {@code durable_work} 表；到期视图片段只暴露 {@code target_kind, target_id,
 * available_at}，配合单语句查询保持同一数据库快照与锁语义。
 */
public final class DurableWorkQueries {

  /**
   * 只读到期视图子查询片段，列为 {@code (target_kind, target_id, available_at)}；供业务 SQL 拼接为 {@code LEFT JOIN}
   * 子查询。
   */
  public static final String DUE_VIEW =
      "(select target_kind, target_id, available_at from durable_work)";

  private final JdbcClient jdbc;

  public DurableWorkQueries(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** 跨全部 target type 判断是否存在以 {@code routeKey} 为路由键的 Work。 */
  public boolean existsByRouteKey(Long routeKey) {
    return jdbc.sql("select exists (select 1 from durable_work where route_key = :routeKey)")
        .param("routeKey", DecimalLongs.requirePositive(routeKey, "routeKey"))
        .query(Boolean.class)
        .single();
  }
}
