package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** Resolves persisted ChatSpace placement to the actual public-root working directory. */
@Repository
public class ChatSpaceThreadWorkspaces implements ThreadWorkspaces {
  private final JdbcClient jdbc;
  private final HarnessPlacementQuery harness;

  public ChatSpaceThreadWorkspaces(JdbcClient jdbc, HarnessPlacementQuery harness) {
    this.jdbc = jdbc;
    this.harness = harness;
  }

  @Override
  public Optional<Directory> find(UUID rootThreadId) {
    List<UUID> roots =
        harness.threadRoots(List.of(rootThreadId)).stream()
            .filter(
                root ->
                    root.threadId().equals(root.rootId())
                        && root.threadId().equals(rootThreadId)
                        && root.kind() == ThreadKind.USER)
            .map(HarnessPlacementQuery.ThreadRoot::sessionId)
            .toList();
    if (roots.size() != 1) {
      return Optional.empty();
    }
    UUID sessionId = roots.getFirst();
    return jdbc.sql(
            """
        select s.session_id, s.environment_id, s.workspace_mode,
               case when s.workspace_mode = 'MANAGED' then w.cwd else s.cwd end as resolved_cwd
        from chat_space_session s
        left join chat_space_thread_workspace w
          on w.session_id = s.session_id and w.thread_id = :thread
        where s.session_id = :session and (s.workspace_mode <> 'MANAGED' or w.cwd is not null)
        """)
        .param("session", sessionId)
        .param("thread", rootThreadId)
        .query(
            (rs, row) -> {
              String cwd = rs.getString("resolved_cwd");
              return new Directory(
                  rs.getObject("session_id", UUID.class),
                  rs.getObject("environment_id", UUID.class),
                  WorkspaceMode.valueOf(rs.getString("workspace_mode")),
                  Objects.requireNonNull(cwd, "persisted workspace directory"));
            })
        .optional();
  }

  /** One bounded space-scoped read for tree projection; never collects an unbounded IN list. */
  public Map<UUID, String> findManagedCwds(UUID spaceId) {
    return jdbc
        .sql(
            """
        select w.thread_id, w.cwd
        from chat_space_thread_workspace w
        join chat_space_session s on s.session_id = w.session_id
        where s.space_id = :space
        """)
        .param("space", spaceId)
        .query((rs, row) -> Map.entry(rs.getObject("thread_id", UUID.class), rs.getString("cwd")))
        .list()
        .stream()
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }
}
