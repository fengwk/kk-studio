package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.User;
import fun.fengwk.kkstudio.platform.harness.access.PublicConversationInputs;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionResourceInputs;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Component
class ExecutionDiscoveryQuery {
  enum Kind {
    GROUP,
    SESSION,
    THREAD,
    AGENT,
    ENVIRONMENT
  }

  enum Scope {
    ALL,
    TOPICS,
    CONTAINERS,
    GROUP,
    SESSION,
    AGENTS,
    ENVIRONMENTS,
    ASSETS
  }

  record Target(Scope scope, @Nullable Long id) {}

  record Row(
      int rank,
      Long id,
      String name,
      @Nullable Long parentId,
      @Nullable String parentName,
      @Nullable Long ownerId,
      @Nullable Long environmentId,
      @Nullable String mode,
      @Nullable String driver,
      @Nullable String description,
      boolean descriptionTruncated) {
    Kind kind() {
      return Kind.values()[rank];
    }
  }

  record WindowRow(Long focus, long rowNumber, long total, Row item) {}

  record Ancestor(Long id, long total) {}

  record Counts(long groups, long sessions) {}

  private record ThreadCount(Long id, long quantity) {}

  // ROOT/TRASH integration point: only normal nodes, with the normal root represented by null
  // parent/group_id. All directory query paths (including known IDs and counts) use these inputs.
  private static final String DIRECTORY =
      """
      directory as (
        select id, parent_group_id, kind, name, position from chat_space_group
        where space_id = :space and kind = 'ROOT'
        union all
        select g.id, case when p.kind = 'NORMAL' then p.id end, g.kind, g.name, g.position
        from chat_space_group g join directory p on p.id = g.parent_group_id
        where g.space_id = :space and g.kind = 'NORMAL'
      ),
      visible_groups as not materialized (
        select id, parent_group_id, name, position from directory where kind = 'NORMAL'),
      visible_sessions as not materialized (
        select s.session_id, case when p.kind = 'NORMAL' then p.id end as group_id,
               s.position, s.environment_id, s.workspace_mode
        from chat_space_session s join directory p on p.id = s.group_id where s.space_id = :space),
      """;

  private static final String TOPIC_INPUTS =
      DIRECTORY
          + "conversation_titles as ("
          + PublicConversationInputs.SESSIONS
          + "),"
          + "public_threads as ("
          + PublicConversationInputs.THREADS
          + "),";

  private static final String SHARES =
      """
      agent_shares as (select agent_id as id, shared_by_user_id as owner_id
                       from chat_space_agent where space_id = :space and not :personal),
      environment_shares as (select environment_id as id, shared_by_user_id as owner_id
                             from chat_space_environment where space_id = :space and not :personal),
      """;

  private static final String GROUPS =
      """
      select 0, g.id, g.name, g.parent_group_id, p.name, g.position, '-infinity'::timestamptz,
             null::bigint, null::bigint, null::text, null::text, null::text, false
      from visible_groups g left join visible_groups p on p.id = g.parent_group_id
      """;
  private static final String SESSIONS =
      """
      select 1, s.session_id, h.name, s.group_id, p.name, s.position, '-infinity'::timestamptz,
             null::bigint, s.environment_id, s.workspace_mode, null::text, null::text, false
      from visible_sessions s join conversation_titles h on h.id = s.session_id
      left join visible_groups p on p.id = s.group_id
      """;
  private static final String THREADS =
      """
      select 2, t.id, t.name, s.session_id, h.name, 0, t.created_at,
             null::bigint, s.environment_id, s.workspace_mode, null::text, null::text, false
      from visible_sessions s join conversation_titles h on h.id = s.session_id
      join public_threads t on t.session_id = s.session_id
      """;
  private static final String AGENTS =
      """
      select 3, a.id, a.name, null::bigint, null::text, 0, '-infinity'::timestamptz,
             a.owner_id, a.environment_id, null::text, a.driver, a.description,
             coalesce(a.description_truncated, false) from (
      """
          + ExecutionResourceInputs.AGENTS
          + ") a";
  private static final String ENVIRONMENTS =
      """
      select 4, e.id, e.name, null::bigint, null::text, 0, '-infinity'::timestamptz,
             e.owner_id, null::bigint, null::text, null::text, null::text, false from (
      """
          + ExecutionResourceInputs.ENVIRONMENTS
          + ") e";

  private static final String RESOURCE_COLUMNS =
      """
      resources(rank, id, name, parent_id, parent_name, position, stamp,
                owner_id, environment_id, mode, driver, description, description_truncated) as (
      """;
  private static final String ORDER = "rank, position, stamp, id";
  private static final String UNION = "\nunion all\n";

  private final JdbcClient jdbc;

  ExecutionDiscoveryQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  Optional<User> account(Long actor) {
    return jdbc.sql(ExecutionResourceInputs.ACCOUNT)
        .param("actor", actor)
        .query(User.class)
        .optional();
  }

  Optional<String> activeSpace(Long space) {
    return jdbc.sql("select title from chat_space where id = :space and archived_at is null")
        .param("space", space)
        .query(String.class)
        .optional();
  }

  Optional<Row> item(Long actor, Long space, Target target, boolean personal, Long id) {
    var rows =
        query(
                actor,
                space,
                target,
                personal,
                false,
                "select * from resources where id = :id limit 2")
            .param("id", id)
            .query(Row.class)
            .list();
    // IDs have per-table keys; ambiguous IDs must not select an arbitrary type.
    return rows.size() == 1 ? Optional.of(rows.getFirst()) : Optional.empty();
  }

  List<Row> page(
      Long actor,
      Long space,
      Target target,
      boolean personal,
      @Nullable String name,
      @Nullable Long from,
      int limit) {
    return query(
            actor,
            space,
            target,
            personal,
            name != null,
            """
        select * from resources r
        where cast(:from as bigint) is null or (r.rank, r.position, r.stamp, r.id) >
          (select rank, position, stamp, id from resources where id = :from)
        order by %s limit :limit
        """
                .formatted(ORDER))
        .param("name", name)
        .param("from", from)
        .param("limit", limit)
        .query(Row.class)
        .list();
  }

  boolean contains(
      Long actor, Long space, Target target, boolean personal, @Nullable String name, Long id) {
    return query(
            actor,
            space,
            target,
            personal,
            name != null,
            "select count(*) = 1 from (select id from resources where id = :id limit 2) anchors")
        .param("name", name)
        .param("id", id)
        .query(Boolean.class)
        .single();
  }

  private JdbcClient.StatementSpec query(
      Long actor, Long space, Target target, boolean personal, boolean find, String select) {
    String extra = "";
    if (find && target.scope == Scope.GROUP) {
      extra =
          """
          descendants(id) as (
            select id from visible_groups where id = :target
            union all
            select g.id from visible_groups g join descendants d on g.parent_group_id = d.id
          ),
          """;
    }
    String source =
        switch (target.scope) {
          case ALL -> GROUPS
              + UNION
              + SESSIONS
              + UNION
              + THREADS
              + UNION
              + AGENTS
              + UNION
              + ENVIRONMENTS;
          case TOPICS -> find
              ? GROUPS + UNION + SESSIONS + UNION + THREADS
              : GROUPS
                  + " where g.parent_group_id is null"
                  + UNION
                  + SESSIONS
                  + " where s.group_id is null";
          case GROUP -> find
              ? GROUPS
                  + " where g.parent_group_id in (select id from descendants)"
                  + UNION
                  + SESSIONS
                  + " where s.group_id in (select id from descendants)"
                  + UNION
                  + THREADS
                  + " where s.group_id in (select id from descendants)"
              : GROUPS
                  + " where g.parent_group_id = :target"
                  + UNION
                  + SESSIONS
                  + " where s.group_id = :target";
          case CONTAINERS -> GROUPS + UNION + SESSIONS;
          case SESSION -> THREADS + " where s.session_id = :target";
          case AGENTS -> AGENTS;
          case ENVIRONMENTS -> ENVIRONMENTS;
          case ASSETS -> AGENTS + UNION + ENVIRONMENTS;
        };
    String inputs =
        switch (target.scope) {
          case ALL -> TOPIC_INPUTS + SHARES;
          case TOPICS, CONTAINERS, GROUP, SESSION -> TOPIC_INPUTS;
          case AGENTS, ENVIRONMENTS, ASSETS -> SHARES;
        };
    String resources;
    // Name filtering belongs to the same relation as anchor validation and pagination.
    if (find) {
      resources =
          RESOURCE_COLUMNS.replace("resources(", "candidates(")
              + source
              + "),"
              + "resources as not materialized (select * from candidates where strpos(lower(name), lower(:name)) > 0) ";
    } else {
      resources = RESOURCE_COLUMNS.replace(" as (", " as not materialized (") + source + ") ";
    }
    return jdbc.sql("with recursive " + inputs + extra + resources + select)
        .param("actor", actor)
        .param("space", space)
        .param("personal", personal)
        .param("target", target.id);
  }

  List<Ancestor> ancestors(Long space, Long session, int limit) {
    return jdbc.sql(
            "with recursive "
                + DIRECTORY
                + """
          lineage(id, parent_id, depth) as (
            select g.id, g.parent_group_id, 1 from visible_sessions s
              join visible_groups g on g.id = s.group_id where s.session_id = :session
            union all
            select g.id, g.parent_group_id, l.depth + 1 from visible_groups g
              join lineage l on g.id = l.parent_id
          )
          select id, count(*) over () as total from lineage order by depth limit :limit
          """)
        .param("space", space)
        .param("session", session)
        .param("limit", limit)
        .query(Ancestor.class)
        .list();
  }

  List<WindowRow> topicWindows(Long space, List<Long> focus, Long thread) {
    return windows(
        jdbc.sql(
                "with recursive "
                    + TOPIC_INPUTS
                    + """
            focus as (
              select id, parent_group_id as parent_id from visible_groups where id in (:focus)
              union all
              select session_id, group_id from visible_sessions where session_id = :session
            ),
            """
                    + RESOURCE_COLUMNS.replace("resources(", "resources(focus, ")
                    + GROUPS.replace("select 0,", "select f.id, 0,")
                    + " join focus f on g.parent_group_id is not distinct from f.parent_id"
                    + UNION
                    + SESSIONS.replace("select 1,", "select f.id, 1,")
                    + " join focus f on s.group_id is not distinct from f.parent_id"
                    + UNION
                    + THREADS.replace("select 2,", "select cast(:thread as bigint), 2,")
                    + " where s.session_id = :session), siblings as (select * from resources),"
                    + WINDOW_SQL)
            .param("space", space)
            .param("focus", focus)
            .param("session", focus.getLast())
            .param("thread", thread));
  }

  List<WindowRow> assetWindow(Long actor, Long space, Scope scope, @Nullable Long current) {
    String source = scope == Scope.AGENTS ? AGENTS : ENVIRONMENTS;
    return windows(
        jdbc.sql(
                "with recursive "
                    + SHARES
                    + RESOURCE_COLUMNS
                    + source
                    + "),"
                    + "siblings as (select cast(:current as bigint) as focus, r.* from resources r),"
                    + WINDOW_SQL)
            .param("actor", actor)
            .param("space", space)
            .param("personal", false)
            .param("current", current));
  }

  private static final String WINDOW_SQL =
      """
      numbered as (
        select *, row_number() over (partition by focus order by %s) as row_number,
               count(*) over (partition by focus) as total from siblings
      ), centered as (
        select *, greatest(1, least(total - 9,
                 coalesce(max(row_number) filter (where id = focus) over (partition by focus), 1) - 4)) as first_row
        from numbered
      )
      select * from centered where row_number between first_row and first_row + 9
      order by focus, row_number
      """
          .formatted(ORDER);

  private List<WindowRow> windows(JdbcClient.StatementSpec query) {
    return query
        .query(
            (rs, i) ->
                new WindowRow(
                    rs.getObject("focus", Long.class),
                    rs.getLong("row_number"),
                    rs.getLong("total"),
                    new Row(
                        rs.getInt("rank"),
                        rs.getObject("id", Long.class),
                        rs.getString("name"),
                        rs.getObject("parent_id", Long.class),
                        rs.getString("parent_name"),
                        rs.getObject("owner_id", Long.class),
                        rs.getObject("environment_id", Long.class),
                        rs.getString("mode"),
                        rs.getString("driver"),
                        rs.getString("description"),
                        rs.getBoolean("description_truncated"))))
        .list();
  }

  Map<Long, Long> threadCounts(Long space, Collection<Long> sessions) {
    if (sessions.isEmpty()) {
      return Map.of();
    }
    return jdbc
        .sql(
            "with recursive "
                + DIRECTORY
                + "public_threads as ("
                + PublicConversationInputs.THREADS
                + ") "
                + "select s.session_id as id, count(t.id) as quantity from visible_sessions s"
                + " left join public_threads t on t.session_id = s.session_id"
                + " where s.session_id in (:sessions) group by s.session_id")
        .param("space", space)
        .param("sessions", sessions)
        .query(ThreadCount.class)
        .list()
        .stream()
        .collect(Collectors.toMap(ThreadCount::id, ThreadCount::quantity));
  }

  Counts childCounts(Long space, Long group) {
    return jdbc.sql(
            "with recursive "
                + DIRECTORY
                + """
          counts as (select
            (select count(*) from visible_groups where parent_group_id = :group) as groups,
            (select count(*) from visible_sessions where group_id = :group) as sessions)
          select * from counts
          """)
        .param("space", space)
        .param("group", group)
        .query(Counts.class)
        .single();
  }
}
