package fun.fengwk.kkstudio.platform.environment;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.platform.account.AssetAccessState;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** Reads Environment ownership and current availability for platform authorization. */
@Component
public class EnvironmentAccessQuery {

  private final JdbcClient jdbcClient;

  public EnvironmentAccessQuery(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public Map<UUID, UUID> activeOwners(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    return jdbcClient
        .sql("select id, owner_user_id from environment where id in (:ids) and deleted_at is null")
        .param("ids", ids)
        .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
        .list()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /** Reads the current Environment owner, deletion state, and owner account state. */
  public Optional<AssetAccessState> find(UUID id) {
    return jdbcClient
        .sql(
            """
            select e.owner_user_id,
                   e.deleted_at is not null as deleted,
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
                    rs.getBoolean("deleted"),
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
