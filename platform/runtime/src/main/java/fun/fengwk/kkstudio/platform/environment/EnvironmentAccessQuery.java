package fun.fengwk.kkstudio.platform.environment;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.orchestration.AssetAccessState;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Reads Environment ownership and current availability for platform authorization. */
@Component
public class EnvironmentAccessQuery {

  private final JdbcClient jdbcClient;

  public EnvironmentAccessQuery(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  /** Reads the current Environment owner, archive state, and owner account state. */
  public Optional<AssetAccessState> find(UUID id) {
    return jdbcClient
        .sql(
            """
            select e.owner_user_id,
                   e.archived_at is not null as archived,
                   u.disabled_at is null as owner_enabled
            from environment e
            join studio_user u on u.id = e.owner_user_id
            where e.id = :id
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
   * Holds a shared lock on the Environment row and then reads its current authorization state in a
   * separate statement. The caller must already hold the Actor and discovered owner account locks
   * in stable order, and compare the returned owner with the discovered owner.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<AssetAccessState> lock(UUID id) {
    boolean exists =
        jdbcClient
            .sql("select id from environment where id = :id for share")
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
