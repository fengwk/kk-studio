package fun.fengwk.kkstudio.platform.catalog;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.orchestration.AssetAccessState;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Reads Agent ownership and current availability for platform authorization. */
@Component
public class AgentAccessQuery {

  public record OwnerRevisionDriver(long revision, String driver) {}

  private final JdbcClient jdbcClient;

  public AgentAccessQuery(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  /** Check the exact owner-scoped edge; locking callers already hold both Agent rows. */
  public boolean hasDelegation(UUID owner, UUID parent, UUID child, boolean lock) {
    return jdbcClient
        .sql(
            "select 1 from agent_subagent where owner_user_id=:owner and agent_id=:parent"
                + " and subagent_id=:child"
                + (lock ? " for share" : ""))
        .param("owner", owner)
        .param("parent", parent)
        .param("child", child)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  /** Reads active Agent revision and driver only within its owner scope. */
  public Optional<OwnerRevisionDriver> findOwnerRevisionDriver(UUID owner, UUID id) {
    return jdbcClient
        .sql(
            "select version, driver from agent where owner_user_id = :owner and id = :id"
                + " and archived_at is null")
        .param("owner", owner)
        .param("id", id)
        .query(
            (rs, rowNum) -> new OwnerRevisionDriver(rs.getLong("version"), rs.getString("driver")))
        .optional();
  }

  /** Reads the current Agent owner, archive state, and owner account state. */
  public Optional<AssetAccessState> find(UUID id) {
    return jdbcClient
        .sql(
            """
            select a.owner_user_id,
                   a.archived_at is not null as archived,
                   u.disabled_at is null as owner_enabled
            from agent a
            join studio_user u on u.id = a.owner_user_id
            where a.id = :id
            """)
        .param("id", id)
        .query(
            (rs, rowNum) ->
                new AssetAccessState(
                    rs.getObject("owner_user_id", UUID.class),
                    rs.getBoolean("archived"),
                    rs.getBoolean("owner_enabled")))
        .optional();
  }

  /**
   * Holds a shared lock on the Agent row and then reads its current authorization state in a
   * separate statement. The caller must already hold the Actor and discovered owner account locks
   * in stable order, and compare the returned owner with the discovered owner.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<AssetAccessState> lock(UUID id) {
    boolean exists =
        jdbcClient
            .sql("select id from agent where id = :id for share")
            .param("id", id)
            .query(UUID.class)
            .optional()
            .isPresent();
    if (!exists) {
      return Optional.empty();
    }
    return find(id);
  }
}
