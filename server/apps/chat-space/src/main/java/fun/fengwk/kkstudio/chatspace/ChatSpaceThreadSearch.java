package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionThreadPage;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

@Component
public class ChatSpaceThreadSearch implements ExecutionOperations.Operation {
  private static final int SCOPE_LIMIT = PublicThreadHistoryQuery.SCOPE_LIMIT;

  private final JdbcClient jdbc;
  private final SpaceAccess access;
  private final HarnessPlacementQuery placement;
  private final PublicThreadHistoryQuery history;
  private final ObjectMapper json;

  public ChatSpaceThreadSearch(
      JdbcClient jdbc,
      SpaceAccess access,
      HarnessPlacementQuery placement,
      PublicThreadHistoryQuery history,
      ObjectMapper json) {
    this.jdbc = jdbc;
    this.access = access;
    this.placement = placement;
    this.history = history;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.search";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
  public ExecutionResult execute(Execution execution, List<String> args) {
    if (args.isEmpty()) {
      return invalid();
    }
    String query = args.getFirst();
    if (query.length() > 1024
        || query.isBlank()
        || query.indexOf(0) >= 0
        || query.getBytes(StandardCharsets.UTF_8).length > 1024) {
      return invalid();
    }
    Long target;
    Long anchor;
    int limit;
    String scope;
    try {
      var options = ExecutionThreadPage.options(args, 1, Set.of("--in", "--from", "--limit"));
      scope = options.get("--in");
      target = scope == null || "topics".equals(scope) ? null : ExecutionThreadPage.id(scope);
      var from = options.get("--from");
      anchor = from == null ? null : ExecutionThreadPage.id(from);
      limit = ExecutionThreadPage.limit(options);
    } catch (IllegalArgumentException badArgs) {
      return invalid();
    }
    if (!visibleSession(execution, execution.rootSession())) {
      return forbidden();
    }
    Long threadTarget = scope == null ? execution.rootThread() : target;
    var candidate =
        threadTarget == null
            ? null
            : placement.threadRoots(List.of(threadTarget)).stream().findFirst().orElse(null);
    List<Long> threads;
    if (scope == null || candidate != null) {
      // An explicit internal or foreign Thread is not an invitation to search a broader scope.
      if (candidate == null
          || !candidate.threadId().equals(candidate.rootId())
          || candidate.kind() != ThreadKind.USER
          || !visibleSession(execution, candidate.sessionId())) {
        return forbidden();
      }
      threads = List.of(candidate.threadId());
    } else if (target != null && visibleSession(execution, target)) {
      threads = history.publicThreads(List.of(target));
    } else {
      List<Long> sessions;
      try {
        sessions = directorySessions(execution.space(), target);
      } catch (ScopeLimit exceeded) {
        return scanLimit(limit);
      }
      if (sessions == null) {
        return forbidden();
      }
      if (sessions.size() > SCOPE_LIMIT) {
        return scanLimit(limit);
      }
      var placements = access.visiblePlacements(execution.actor(), sessions);
      threads =
          history.publicThreads(
              sessions.stream()
                  .filter(
                      id ->
                          placements.containsKey(id)
                              && execution.space().equals(placements.get(id).spaceId()))
                  .toList());
    }
    if (threads.size() > SCOPE_LIMIT) {
      return scanLimit(limit);
    }
    return ExecutionThreadPage.render(
        json, history.search(threads, anchor, query, limit), limit, false);
  }

  private boolean visibleSession(Execution execution, Long session) {
    return access
        .visiblePlacement(execution.actor(), session)
        .filter(p -> execution.space().equals(p.spaceId()))
        .isPresent();
  }

  private @Nullable List<Long> directorySessions(Long space, @Nullable Long group) {
    if (group == null) {
      return jdbc.sql(
              """
          select i.session_id from chat_space_session i
          join chat_space_group g on g.id = i.group_id and g.kind <> 'TRASH'
          where i.space_id = :space limit :max
          """)
          .param("space", space)
          .param("max", SCOPE_LIMIT + 1)
          .query(Long.class)
          .list();
    }
    var groups =
        jdbc.sql(
                """
        with recursive subtree as (
          select id from chat_space_group where id = :group and space_id = :space and kind = 'NORMAL'
          union all
          select g.id from subtree s join chat_space_group g on g.parent_group_id = s.id
          where g.space_id = :space and g.kind = 'NORMAL'
        )
        select id from subtree limit :max
        """)
            .param("space", space)
            .param("group", group)
            .param("max", SCOPE_LIMIT + 1)
            .query(Long.class)
            .list();
    if (groups.isEmpty()) {
      return null;
    }
    if (groups.size() > SCOPE_LIMIT) {
      // No unverified partial results from a directory whose scope exceeds the budget.
      throw new ScopeLimit();
    }
    return jdbc.sql(
            """
        select session_id from chat_space_session where space_id = :space and group_id in (:groups)
        limit :max
        """)
        .param("space", space)
        .param("groups", groups)
        .param("max", SCOPE_LIMIT + 1)
        .query(Long.class)
        .list();
  }

  private ExecutionResult scanLimit(int limit) {
    return ExecutionThreadPage.render(
        json, new PublicThreadHistoryQuery.Rows(false, true, false, List.of()), limit, false);
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static ExecutionResult forbidden() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  private static class ScopeLimit extends RuntimeException {}
}
