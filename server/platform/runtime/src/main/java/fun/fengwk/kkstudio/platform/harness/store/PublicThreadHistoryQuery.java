package fun.fengwk.kkstudio.platform.harness.store;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Bounded read model. Callers must authorize scope in the same repeatable-read transaction. */
@Repository
public class PublicThreadHistoryQuery {
  public static final int SCOPE_LIMIT = 128;
  private static final int SCAN_LIMIT = 20_000;

  // Keep recursive rows narrow. The nearest newer boundary on *this path* determines whether
  // a native launch has been superseded by its ordinary USER message (HistoryBodyMessages).
  private static final String WALK =
      """
      with recursive walk as (
        select t.id as thread_id, e.id, e.parent_entry_id, e.kind, e.sequence, 0 as depth,
          cast(null as varchar) as boundary,
          case when cast(:anchor as bigint) is null then -1 when e.id = :anchor and (%s) then 0 end as anchor_depth,
          0 as older
        from harness_thread t join harness_entry e on e.id = t.head_entry_id
        where t.id = any(:threads) and t.kind = 'USER'
          and t.parent_thread_id is null and t.root_thread_id = t.id
        union all
        select w.thread_id, e.id, e.parent_entry_id, e.kind, e.sequence, w.depth + 1,
          b.boundary,
          case when e.id = :anchor and (%s) then w.depth + 1 else w.anchor_depth end,
          w.older + case when w.depth > w.anchor_depth and (%s) then 1 else 0 end
        from walk w
        cross join lateral (
          select id, parent_entry_id, kind, sequence from harness_entry where id = w.parent_entry_id limit 1
        ) e
        cross join lateral (values (case when w.kind in ('TURN_START','NATIVE_LAUNCH','NATIVE_TERMINAL')
          then w.kind else w.boundary end)) b(boundary)
        where :search or w.older < :limit
      ), scanned as materialized (
        select * from walk limit :scan
      )
      """;

  private static final String VISIBLE =
      """
      w.kind in ('MESSAGE','CUSTOM_MESSAGE','ASSISTANT_ABORTED','TURN_START','TURN_END',
                 'NATIVE_TERMINAL','COMPACTION_END','STOP','ASSISTANT_ERROR')
      or (w.kind = 'NATIVE_LAUNCH' and w.boundary is distinct from 'TURN_START')
      """;

  // Inspect only top-level shared text, never provider blocks, thinking, resource previews,
  // nested tool output or opaque driver data. WITH ORDINALITY keeps native input/block order.
  private static final String TEXT_BLOCKS =
      """
      select m.msg ->> 'role' as role, b.block ->> 'text' as body, m.pos as message_pos, b.pos
      from jsonb_array_elements(case e.kind
        when 'NATIVE_LAUNCH' then e.payload -> 'input'
        when 'NATIVE_TERMINAL' then e.payload -> 'unansweredInput'
        when 'MESSAGE' then jsonb_build_array(e.payload -> 'message')
        when 'CUSTOM_MESSAGE' then jsonb_build_array(e.payload -> 'message')
        when 'ASSISTANT_ABORTED' then jsonb_build_array(e.payload -> 'message')
        else '[]'::jsonb end) with ordinality m(msg, pos)
      cross join lateral jsonb_array_elements(m.msg -> 'contents') with ordinality b(block, pos)
      where b.block ->> 'type' = 'text'
        and (m.msg ->> 'role' = 'USER' or (m.msg ->> 'role' = 'ASSISTANT'
          and e.kind not in ('NATIVE_LAUNCH','NATIVE_TERMINAL')))
      """;

  private static final String PATH =
      WALK.formatted(
          VISIBLE.replace("w.kind", "e.kind").replace("w.boundary", "null::varchar"),
          VISIBLE.replace("w.kind", "e.kind").replace("w.boundary", "b.boundary"),
          VISIBLE);

  private static final String HISTORY =
      PATH
          + """
      , visible as materialized (
        select w.*, row_number() over (order by w.depth) as rank
        from scanned w where (%s)
          and (:around or w.depth > w.anchor_depth)
      ), bounds as (
        select count(*) as total,
          coalesce(max(rank) filter (where id = :anchor), 0) as center
        from visible
      ), page_start as (
        select total, center, case when :around
          then greatest(0, least(center - 1 - :limit / 2, total - :limit)) else 0 end as skip
        from bounds
      ), page as (
        select v.* from visible v cross join page_start s
        where v.rank > s.skip and v.rank <= s.skip + :limit
      ), info as (
        select (cast(:anchor as bigint) is null or exists (
          select from scanned w where w.id = :anchor and (%s)
        )) as anchor_valid,
        (select count(*) = :scan from scanned) and not exists (select from scanned where parent_entry_id is null or older >= :limit) as exhausted,
        s.total > s.skip + :limit as more
        from page_start s
      )
      select info.*, p.thread_id, p.id, p.kind,
        case when e.kind in ('MESSAGE','CUSTOM_MESSAGE','ASSISTANT_ABORTED') then e.payload #>> '{message,role}'
             when e.kind in ('NATIVE_LAUNCH','NATIVE_TERMINAL') and text.body is not null then 'USER' end as role,
        case when e.kind in ('TURN_END','COMPACTION_END') then e.payload ->> 'outcome'
             when e.kind = 'NATIVE_TERMINAL' then e.payload ->> 'status' end as outcome,
        left(text.body, :chars) as text, coalesce(length(text.body) > :chars, false) as truncated
      from info left join page p on true
      left join lateral (select kind, payload from harness_entry where id = p.id limit 1) e on true
      left join lateral (
        select string_agg(left(b.body, :chars + 1), E'\\n' order by b.message_pos, b.pos) as body
        from lateral (%s) b
      ) text on true
      order by p.rank
      """
              .formatted(VISIBLE, VISIBLE, TEXT_BLOCKS);

  private static final String SEARCH =
      PATH
          + """
      , budget as (select count(*) = :scan as exhausted from scanned),
      candidates as materialized (
        select distinct on (w.id) w.id, w.thread_id, w.sequence
        from scanned w cross join budget
        where not budget.exhausted and (w.kind in ('MESSAGE','CUSTOM_MESSAGE','NATIVE_TERMINAL')
          or (w.kind = 'NATIVE_LAUNCH' and w.boundary is distinct from 'TURN_START'))
        order by w.id, w.thread_id
      ), matches as materialized (
        select c.*, e.kind, hit.role, hit.text, hit.truncated
        from candidates c
        cross join lateral (select kind, payload from harness_entry where id = c.id limit 1) e
        cross join lateral (
          select b.role, substr(b.body, greatest(1, hit.at - 32), :chars) as text,
            hit.at > 33 or length(b.body) >= greatest(1, hit.at - 32) + :chars as truncated
          from lateral (%s) b
          cross join lateral (select strpos(lower(b.body), lower(:query)) as at) hit
          where hit.at > 0
          order by b.message_pos, b.pos limit 1
        ) hit
      ), anchor as (select sequence, id from matches where id = :anchor),
      page as (
        select m.* from matches m
        where cast(:anchor as bigint) is null or (m.sequence, m.id) < (select sequence, id from anchor)
        order by m.sequence desc, m.id desc limit :limit + 1
      )
      select budget.*, (cast(:anchor as bigint) is null or exists(select from anchor)) as anchor_valid,
        false as more, page.*, cast(null as text) as outcome
      from budget left join page on true order by page.sequence desc, page.id desc
      """
              .formatted(TEXT_BLOCKS);

  private final JdbcClient jdbc;

  public PublicThreadHistoryQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public List<Long> publicThreads(Collection<Long> sessions) {
    if (sessions.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select id from harness_thread where session_id = any(:sessions) and kind = 'USER'
          and parent_thread_id is null and root_thread_id = id
        limit :max
        """)
        .param("sessions", array(sessions))
        .param("max", SCOPE_LIMIT + 1)
        .query(Long.class)
        .list();
  }

  public record Item(
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long threadId,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long entryId,
      String kind,
      @Nullable String role,
      @Nullable String outcome,
      @Nullable String text,
      boolean truncated) {}

  public record Rows(boolean anchorValid, boolean exhausted, boolean more, List<Item> items) {}

  public Rows history(Long thread, @Nullable Long anchor, boolean around, int limit, int chars) {
    return statement(HISTORY, List.of(thread), anchor, false, limit, chars)
        .param("around", around)
        .query(PublicThreadHistoryQuery::rows);
  }

  public Rows search(Collection<Long> threads, @Nullable Long anchor, String query, int limit) {
    return statement(SEARCH, threads, anchor, true, limit, 256)
        .param("query", query)
        .query(PublicThreadHistoryQuery::rows);
  }

  private JdbcClient.StatementSpec statement(
      String sql,
      Collection<Long> threads,
      @Nullable Long anchor,
      boolean search,
      int limit,
      int chars) {
    return jdbc.sql(sql)
        .param("threads", array(threads))
        .param("anchor", anchor)
        .param("search", search)
        .param("limit", limit)
        .param("chars", chars)
        .param("scan", SCAN_LIMIT + 1);
  }

  private static SqlArrayValue array(Collection<Long> ids) {
    return new SqlArrayValue("bigint", ids.toArray());
  }

  private static Rows rows(ResultSet rs) throws SQLException {
    rs.next(); // Metadata always produces one row, even when there is no page.
    boolean valid = rs.getBoolean("anchor_valid");
    boolean exhausted = rs.getBoolean("exhausted");
    boolean more = rs.getBoolean("more");
    var items = new ArrayList<Item>();
    do {
      Long entry = rs.getObject("id", Long.class);
      if (entry != null) {
        items.add(
            new Item(
                rs.getObject("thread_id", Long.class),
                entry,
                rs.getString("kind"),
                rs.getString("role"),
                rs.getString("outcome"),
                rs.getString("text"),
                rs.getBoolean("truncated")));
      }
    } while (rs.next());
    return new Rows(valid, exhausted, more, List.copyOf(items));
  }
}
