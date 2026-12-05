package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;

import java.util.Optional;
import java.util.UUID;

@Repository
class ChatSpaceJdbcRelations implements ChatSpaceRelations {
  private final JdbcClient jdbc;

  ChatSpaceJdbcRelations(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Role> membership(UUID spaceId, UUID userId) {
    return member(spaceId, userId, "");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Role> lockMembership(UUID spaceId, UUID userId, boolean exclusiveSpace) {
    var space =
        jdbc.sql(
                "select id from chat_space where id = :space"
                    + (exclusiveSpace ? " for update" : " for share"))
            .param("space", spaceId)
            .query(UUID.class)
            .optional();
    return space.isEmpty() ? Optional.empty() : member(spaceId, userId, " for share");
  }

  private Optional<Role> member(UUID spaceId, UUID userId, String lock) {
    return jdbc.sql(
            "select role from chat_space_member where chat_space_id = :space and user_id = :user"
                + lock)
        .param("space", spaceId)
        .param("user", userId)
        .query((rs, row) -> Role.valueOf(rs.getString(1)))
        .optional();
  }

  @Override
  public boolean shared(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId) {
    return share(spaceId, kind, assetId, ownerId, "");
  }

  @Override
  public int visibleSharedAgentCount(UUID userId, UUID agentId) {
    return jdbc.sql(
            "select count(distinct s.id)::int from chat_space_agent a"
                + " join chat_space s on s.id = a.chat_space_id and s.archived_at is null"
                + " join chat_space_member m on m.chat_space_id = s.id and m.user_id = :user"
                + " where a.agent_id = :agent and a.shared_by_user_id = :user")
        .param("user", userId)
        .param("agent", agentId)
        .query(Integer.class)
        .single();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockShare(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId) {
    return share(spaceId, kind, assetId, ownerId, " for share");
  }

  private boolean share(UUID spaceId, AssetKind kind, UUID assetId, UUID ownerId, String lock) {
    return jdbc.sql(
            "select shared_by_user_id from "
                + shareTable(kind)
                + " where chat_space_id = :space and "
                + assetColumn(kind)
                + " = :asset and shared_by_user_id = :owner"
                + lock)
        .param("space", spaceId)
        .param("asset", assetId)
        .param("owner", ownerId)
        .query(UUID.class)
        .optional()
        .isPresent();
  }

  @Override
  public Optional<Placement> placement(ItemKind kind, UUID itemId) {
    return placementQuery(kind, itemId).query(Placement.class).optional();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Placement> lockPlacement(UUID spaceId, ItemKind kind, UUID itemId) {
    return jdbc.sql(selection(kind) + " and chat_space_id = :space for share")
        .param("item", itemId)
        .param("space", spaceId)
        .query(Placement.class)
        .optional();
  }

  private JdbcClient.StatementSpec placementQuery(ItemKind kind, UUID itemId) {
    return jdbc.sql(selection(kind)).param("item", itemId);
  }

  private static String selection(ItemKind kind) {
    return "select chat_space_id as space_id, environment_id, cwd from chat_space_item where "
        + (kind == ItemKind.SESSION ? "harness_session_id" : "canvas_id")
        + " = :item";
  }

  static String shareTable(AssetKind kind) {
    return switch (kind) {
      case ENVIRONMENT -> "chat_space_environment";
      case AGENT -> "chat_space_agent";
    };
  }

  static String assetColumn(AssetKind kind) {
    return switch (kind) {
      case ENVIRONMENT -> "environment_id";
      case AGENT -> "agent_id";
    };
  }
}
