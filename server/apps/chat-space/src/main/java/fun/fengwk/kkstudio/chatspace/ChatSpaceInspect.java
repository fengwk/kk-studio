package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.SessionTitle;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Paged directory metadata only; the execution gateway authenticates the calling shell. */
@Component
class ChatSpaceInspect implements Operation {
  private static final int PAGE_SIZE = 100;
  private static final ObjectMapper JSON = new ObjectMapper();

  private enum Kind {
    GROUP,
    SESSION,
    CANVAS,
    BRANCH
  }

  private record Cursor(
      UUID space, Kind scope, @Nullable UUID parentId, Kind afterKind, @Nullable UUID afterId) {
    String encode() {
      return space
          + ":"
          + scope
          + ":"
          + (parentId == null ? "-" : parentId)
          + ":"
          + afterKind
          + ":"
          + (afterId == null ? "-" : afterId);
    }
  }

  private record Row(int rank, UUID id, @Nullable String title, int position) {}

  public record Entry(
      Kind kind,
      UUID id,
      String title,
      @Nullable Integer position,
      @Nullable String childrenCursor) {}

  public record Space(UUID id, String title) {}

  public record Response(
      Space space,
      UUID environmentId,
      String cwd,
      @Nullable UUID parentId,
      List<Entry> entries,
      @Nullable String nextCursor) {}

  private final JdbcClient jdbc;
  private final ChatSpaceAccess access;
  private final HarnessPlacementQuery harness;
  private final ChatSpaceCanvases canvases;

  ChatSpaceInspect(
      JdbcClient jdbc,
      ChatSpaceAccess access,
      HarnessPlacementQuery harness,
      ChatSpaceCanvases canvases) {
    this.jdbc = jdbc;
    this.access = access;
    this.harness = harness;
    this.canvases = canvases;
  }

  @Override
  public String name() {
    return "space.inspect";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionResult execute(Execution execution, List<String> args) {
    Cursor cursor;
    try {
      cursor = readCursor(execution.space(), args);
    } catch (IllegalArgumentException ex) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (access
        .visiblePlacement(execution.actor(), ItemKind.SESSION, execution.session())
        .filter(
            placement ->
                execution.space().equals(placement.spaceId())
                    && execution.environment().equals(placement.environmentId())
                    && execution.cwd().equals(placement.cwd()))
        .isEmpty()) {
      return forbidden();
    }

    List<Entry> entries;
    if (cursor.scope() == Kind.SESSION) {
      // A cursor is an offset, not authority to open a Session outside the execution's space.
      if (access
          .visiblePlacement(execution.actor(), ItemKind.SESSION, cursor.parentId())
          .filter(placement -> execution.space().equals(placement.spaceId()))
          .isEmpty()) {
        return forbidden();
      }
      entries =
          harness.publicBranchPage(cursor.parentId(), cursor.afterId(), PAGE_SIZE + 1).stream()
              .map(branch -> new Entry(Kind.BRANCH, branch.id(), branch.title(), null, null))
              .toList();
    } else {
      entries = directoryPage(cursor);
    }
    String next = null;
    if (entries.size() > PAGE_SIZE) {
      entries = entries.subList(0, PAGE_SIZE);
      Entry last = entries.getLast();
      next =
          new Cursor(cursor.space(), cursor.scope(), cursor.parentId(), last.kind(), last.id())
              .encode();
    }
    String title =
        jdbc.sql("select title from chat_space where id = :space")
            .param("space", execution.space())
            .query(String.class)
            .single();
    return ExecutionOperations.success(
        JSON,
        new Response(
            new Space(execution.space(), title),
            execution.environment(),
            execution.cwd(),
            cursor.parentId(),
            entries,
            next));
  }

  private List<Entry> directoryPage(Cursor cursor) {
    var rows =
        jdbc.sql(
                """
        select rank, id, title, position from (
          select 0 as rank, id, name as title, position from chat_space_group
          where chat_space_id = :space and parent_id is not distinct from cast(:parent as uuid)
          union all
          select 1, harness_session_id, null, position from chat_space_item
          where chat_space_id = :space and group_id is not distinct from cast(:parent as uuid)
            and harness_session_id is not null
          union all
          select 2, canvas_id, null, position from chat_space_item
          where chat_space_id = :space and group_id is not distinct from cast(:parent as uuid)
            and canvas_id is not null
        ) as children
        where cast(:after as uuid) is null or (rank, id) > (:rank, :after)
        order by rank, id limit :limit
        """)
            .param("space", cursor.space())
            .param("parent", cursor.parentId())
            .param("after", cursor.afterId())
            .param("rank", rank(cursor.afterKind()))
            .param("limit", PAGE_SIZE + 1)
            .query(Row.class)
            .list();
    var sessionTitles =
        harness
            .sessions(rows.stream().filter(row -> row.rank() == 1).map(Row::id).toList())
            .stream()
            .collect(Collectors.toMap(SessionTitle::id, SessionTitle::title));
    var canvasIds = rows.stream().filter(row -> row.rank() == 2).map(Row::id).toList();
    Map<UUID, String> canvasTitles =
        canvasIds.isEmpty() ? Map.of() : canvases.findTitles(canvasIds);
    return rows.stream()
        .map(
            row -> {
              if (row.rank() == 2) {
                return new Entry(
                    Kind.CANVAS, row.id(), canvasTitles.get(row.id()), row.position(), null);
              }
              Kind kind = row.rank() == 0 ? Kind.GROUP : Kind.SESSION;
              var children =
                  new Cursor(
                      cursor.space(),
                      kind,
                      row.id(),
                      kind == Kind.GROUP ? Kind.GROUP : Kind.BRANCH,
                      null);
              return new Entry(
                  kind,
                  row.id(),
                  kind == Kind.GROUP ? row.title() : sessionTitles.get(row.id()),
                  row.position(),
                  children.encode());
            })
        .toList();
  }

  private static int rank(Kind kind) {
    return switch (kind) {
      case GROUP -> 0;
      case SESSION -> 1;
      case CANVAS -> 2;
      case BRANCH -> throw new IllegalArgumentException("branch is not a directory rank");
    };
  }

  private static Cursor readCursor(UUID space, List<String> args) {
    if (args.isEmpty()) {
      return new Cursor(space, Kind.GROUP, null, Kind.GROUP, null);
    }
    if (args.size() != 2 || !"--cursor".equals(args.getFirst()) || args.get(1).length() > 128) {
      throw new IllegalArgumentException("invalid cursor arguments");
    }
    String input = args.get(1);
    String[] fields = input.split(":", -1);
    if (fields.length != 5 || !space.toString().equals(fields[0])) {
      throw new IllegalArgumentException("invalid cursor scope");
    }
    Kind scope = Kind.valueOf(fields[1]);
    Kind afterKind = Kind.valueOf(fields[3]);
    var cursor = new Cursor(space, scope, cursorId(fields[2]), afterKind, cursorId(fields[4]));
    if (scope == Kind.BRANCH
        || scope == Kind.CANVAS
        || (scope == Kind.SESSION) != (afterKind == Kind.BRANCH)
        || (scope == Kind.SESSION && cursor.parentId() == null)
        || !cursor.encode().equals(input)) {
      throw new IllegalArgumentException("invalid cursor fields");
    }
    return cursor;
  }

  private static @Nullable UUID cursorId(String field) {
    return "-".equals(field) ? null : UUID.fromString(field);
  }

  private static ExecutionResult forbidden() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }
}
