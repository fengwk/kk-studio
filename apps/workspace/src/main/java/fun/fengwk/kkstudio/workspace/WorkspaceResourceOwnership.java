package fun.fengwk.kkstudio.workspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Repository
class WorkspaceResourceOwnership implements ResourceOwnership {
  private final JdbcClient jdbc;

  private final WorkspaceService workspaces;

  WorkspaceResourceOwnership(JdbcClient jdbc, WorkspaceService workspaces) {
    this.jdbc = jdbc;
    this.workspaces = workspaces;
  }

  @Override
  public boolean lockMember(UUID workspaceId, UUID userId) {
    return workspaces.lockMember(workspaceId, userId);
  }

  @Override
  public Map<UUID, Placement> findPlacements(
      Kind kind, Collection<UUID> ids, @Nullable UUID userId) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    String column =
        switch (kind) {
          case SESSION -> "session_id";
          case CANVAS -> "canvas_id";
        };
    return jdbc
        .sql(
            """
        select r.id, w.id as workspace_id, w.title, m.user_id is not null as member
        from workspace_resource r join workspace w on w.id = r.workspace_id
        left join workspace_member m on m.workspace_id = w.id and m.user_id = cast(:user as uuid)
        where r.%s = any(cast(:ids as uuid[]))
        """
                .formatted(column))
        .param("ids", ids.toArray(UUID[]::new))
        .param("user", userId)
        .query(
            (rs, index) ->
                Map.entry(
                    rs.getObject("id", UUID.class),
                    new Placement(
                        rs.getObject("workspace_id", UUID.class),
                        rs.getString("title"),
                        rs.getBoolean("member"))))
        .list()
        .stream()
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }
}
