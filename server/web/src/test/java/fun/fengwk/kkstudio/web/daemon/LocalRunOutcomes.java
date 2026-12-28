package fun.fengwk.kkstudio.web.daemon;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * 从保留的历史读取一次本地运行的结局；运行记录在确认退出后已删除。
 *
 * @param endEntryId 该运行最后一个闭合事实
 * @param status 首个闭合事实的结论：即本次输入自身的结果，不受末尾补记的插话影响
 */
public record LocalRunOutcomes(UUID endEntryId, String status) {

  /** 运行的起点可能是原生启动或压缩协调；结局取同一控制身份在起点之后最近的闭合事实，不越过下一次启动。 */
  public static Optional<LocalRunOutcomes> find(JdbcTemplate jdbc, UUID runId) {
    return jdbc
        .query(
            """
            select e.id, first_value(coalesce(e.payload ->> 'outcome', e.payload ->> 'status'))
                over (order by e.sequence) as outcome
            from harness_execution_exit x
            join harness_entry launch on launch.id = x.turn_start_entry_id
            join harness_entry e on e.session_id = launch.session_id and e.sequence > launch.sequence
            left join harness_entry closed on closed.id = coalesce(
                e.payload ->> 'turnStartEntryId', e.payload ->> 'compactionStartEntryId')::uuid
            where x.execution_id = ?
              and e.kind in ('TURN_END', 'COMPACTION_END', 'NATIVE_TERMINAL')
              and coalesce(closed.payload ->> 'identity', e.payload ->> 'identity')
                  = launch.payload ->> 'identity'
              and not exists (
                select 1 from harness_entry later
                where later.session_id = launch.session_id and later.kind = 'NATIVE_LAUNCH'
                  and later.payload ->> 'identity' = launch.payload ->> 'identity'
                  and later.sequence > launch.sequence and later.sequence < e.sequence)
            order by e.sequence desc limit 1
            """,
            (rs, row) ->
                new LocalRunOutcomes(
                    rs.getObject("id", UUID.class),
                    switch (rs.getString("outcome")) {
                      case "COMPLETED", "SUCCEEDED" -> "SUCCEEDED";
                      case "FAILED" -> "FAILED";
                      case "STOPPED", "CANCELLED" -> "CANCELLED";
                      default -> throw new IllegalStateException(rs.getString("outcome"));
                    }),
            runId)
        .stream()
        .findFirst();
  }
}
