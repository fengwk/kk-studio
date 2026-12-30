package fun.fengwk.kkstudio.studio;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.harness.access.PublicConversationInputs;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionResourceInputs;

import java.util.List;
import java.util.Optional;

@Repository
class ExecutionDiscoveryQuery {
  record User(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String username) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Item(
      String type,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
      String name,
      @JsonFormat(shape = JsonFormat.Shape.STRING) @Nullable Long parentId,
      @Nullable String workspaceMode,
      @Nullable Long threadCount) {}

  private static final String INPUTS =
      "with sessions as ("
          + PublicConversationInputs.SESSIONS
          + "), threads as ("
          + PublicConversationInputs.THREADS
          + ") ";
  private static final String DIRECTORY =
      INPUTS
          + """
    , items as (
      select 'FOLDER' as type, id, name, parent_id, null::text as workspace_mode, null::bigint as thread_count, position
      from space_folder where space_id = :space
      union all
      select 'SESSION', s.id, s.name, d.folder_id, d.workspace_mode,
        (select count(*) from threads t where t.session_id = s.id), d.position
      from space_session d join sessions s on s.id = d.session_id where d.space_id = :space
    )
    """;
  private final JdbcClient jdbc;

  ExecutionDiscoveryQuery(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  record Environment(
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
      String name,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long ownerId) {}

  List<Environment> environments(Long actor, @Nullable Long id) {
    var stmt =
        jdbc.sql(
                ExecutionResourceInputs.ENVIRONMENTS
                    + (id == null ? " order by name,id" : " and e.id=:id"))
            .param("actor", actor);
    if (id != null) {
      stmt.param("id", id);
    }
    return stmt.query(Environment.class).list();
  }

  Optional<User> account(Long actor) {
    return jdbc.sql(ExecutionResourceInputs.ACCOUNT)
        .param("actor", actor)
        .query(User.class)
        .optional();
  }

  boolean publicThread(Long session, Long thread) {
    return jdbc.sql(
            INPUTS
                + "select exists(select 1 from threads where id=:thread and session_id=:session)")
        .param("session", session)
        .param("thread", thread)
        .query(Boolean.class)
        .single();
  }

  List<Item> threads(Long session) {
    return jdbc.sql(
            INPUTS
                + """
      select 'THREAD' as type, id, name, session_id as parent_id, null::text as workspace_mode,
             null::bigint as thread_count from threads where session_id=:session order by created_at,id
      """)
        .param("session", session)
        .query(Item.class)
        .list();
  }

  Optional<Item> item(Long space, String type, Long id) {
    return jdbc.sql(DIRECTORY + "select * from items where type=:type and id=:id")
        .param("space", space)
        .param("type", type)
        .param("id", id)
        .query(Item.class)
        .optional();
  }

  boolean anchorMissing(Long space, ExecutionDiscoveryArgs args) {
    return jdbc.sql(
            DIRECTORY
                + "select not exists(select 1 from items where id=:anchor and parent_id is not distinct from :parent)")
        .param("space", space)
        .param("anchor", args.from())
        .param("parent", args.id())
        .query(Boolean.class)
        .single();
  }

  List<Item> page(Long space, ExecutionDiscoveryArgs args) {
    String after =
        args.from() == null
            ? ""
            : "where (type, position, id) > (select type, position, id from siblings where id=:anchor) ";
    var statement =
        jdbc.sql(
                DIRECTORY
                    + ", siblings as (select * from items where parent_id is not distinct from :parent) select * from siblings "
                    + after
                    + "order by type, position, id limit :limit")
            .param("space", space)
            .param("parent", args.id())
            .param("limit", args.limit() + 1);
    if (args.from() != null) {
      statement.param("anchor", args.from());
    }
    return statement.query(Item.class).list();
  }
}
