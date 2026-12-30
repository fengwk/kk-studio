package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Rows;

import java.util.List;
import java.util.Optional;

@Service
class ChatSpaceThreadSearch {
  sealed interface Scope {}

  enum StandardScope implements Scope {
    CURRENT,
    TOPICS
  }

  record ById(Long id) implements Scope {}

  private static final int SCOPE_LIMIT = PublicThreadHistoryQuery.SCOPE_LIMIT;

  private final JdbcClient jdbc;
  private final SpaceAccess access;
  private final HarnessPlacementQuery placement;
  private final PublicThreadHistoryQuery history;

  ChatSpaceThreadSearch(
      JdbcClient jdbc,
      SpaceAccess access,
      HarnessPlacementQuery placement,
      PublicThreadHistoryQuery history) {
    this.jdbc = jdbc;
    this.access = access;
    this.placement = placement;
    this.history = history;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
  public Optional<Rows> search(
      Execution execution, Scope scope, String query, @Nullable Long anchor, int limit) {
    if (!visibleSession(execution, execution.rootSession())) {
      return Optional.empty();
    }
    Long target =
        switch (scope) {
          case StandardScope.CURRENT -> execution.rootThread();
          case StandardScope.TOPICS -> null;
          case ById byId -> byId.id();
        };
    var candidate =
        target == null
            ? null
            : placement.threadRoots(List.of(target)).stream().findFirst().orElse(null);
    List<Long> threads;
    if (scope == StandardScope.CURRENT || candidate != null) {
      // An explicit internal or foreign Thread is not an invitation to search a broader scope.
      if (candidate == null
          || !candidate.threadId().equals(candidate.rootId())
          || candidate.kind() != ThreadKind.USER
          || !visibleSession(execution, candidate.sessionId())) {
        return Optional.empty();
      }
      threads = List.of(candidate.threadId());
    } else if (target != null && visibleSession(execution, target)) {
      threads = history.publicThreads(List.of(target));
    } else {
      List<Long> sessions;
      try {
        sessions = directorySessions(execution.space(), target);
      } catch (ScopeLimit exceeded) {
        return scanLimit();
      }
      if (sessions == null) {
        return Optional.empty();
      }
      if (sessions.size() > SCOPE_LIMIT) {
        return scanLimit();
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
      return scanLimit();
    }
    return Optional.of(history.search(threads, anchor, query, limit));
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

  private static Optional<Rows> scanLimit() {
    return Optional.of(new Rows(false, true, false, List.of()));
  }

  private static class ScopeLimit extends RuntimeException {}
}
