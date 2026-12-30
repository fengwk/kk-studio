package fun.fengwk.kkstudio.studio;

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
class SpaceThreadSearch {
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

  SpaceThreadSearch(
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
    if (access
        .visiblePlacement(execution.actor(), execution.rootSession())
        .filter(p -> execution.space().equals(p.spaceId()))
        .isEmpty()) {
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
        Long space = execution.space();
        if (target != null) {
          space =
              jdbc.sql("select space_id from space_folder where id = :id")
                  .param("id", target)
                  .query(Long.class)
                  .optional()
                  .orElse(null);
          if (space == null || !access.isMember(execution.actor(), space)) {
            return Optional.empty();
          }
        }
        sessions = directorySessions(space, target);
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
      threads = history.publicThreads(sessions.stream().filter(placements::containsKey).toList());
    }
    if (threads.size() > SCOPE_LIMIT) {
      return scanLimit();
    }
    return Optional.of(history.search(threads, anchor, query, limit));
  }

  private boolean visibleSession(Execution execution, Long session) {
    return access.visiblePlacement(execution.actor(), session).isPresent();
  }

  private @Nullable List<Long> directorySessions(Long space, @Nullable Long folder) {
    if (folder == null) {
      return jdbc.sql(
              """
          select i.session_id from space_session i
          where i.space_id = :space limit :max
          """)
          .param("space", space)
          .param("max", SCOPE_LIMIT + 1)
          .query(Long.class)
          .list();
    }
    var folders =
        jdbc.sql(
                """
        with recursive subtree as (
          select id from space_folder where id = :folder and space_id = :space
          union all
          select g.id from subtree s join space_folder g on g.parent_id = s.id
          where g.space_id = :space
        )
        select id from subtree limit :max
        """)
            .param("space", space)
            .param("folder", folder)
            .param("max", SCOPE_LIMIT + 1)
            .query(Long.class)
            .list();
    if (folders.isEmpty()) {
      return null;
    }
    if (folders.size() > SCOPE_LIMIT) {
      // No unverified partial results from a directory whose scope exceeds the budget.
      throw new ScopeLimit();
    }
    return jdbc.sql(
            """
        select session_id from space_session where space_id = :space and folder_id in (:folders)
        limit :max
        """)
        .param("space", space)
        .param("folders", folders)
        .param("max", SCOPE_LIMIT + 1)
        .query(Long.class)
        .list();
  }

  private static Optional<Rows> scanLimit() {
    return Optional.of(new Rows(false, true, false, List.of()));
  }

  private static class ScopeLimit extends RuntimeException {}
}
