package fun.fengwk.kkstudio.platform.catalog.provider;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Owner-scoped JdbcClient repository for {@code provider}. */
@Repository
public class ProviderRepository {

  private static final String COLUMNS =
      "id, owner_user_id, name, description, kind, base_url, credential, config, "
          + "version, created_at, updated_at";

  private static final RowMapper<Provider> ROW_MAPPER =
      (rs, rowNum) ->
          new Provider(
              rs.getObject("id", UUID.class),
              rs.getObject("owner_user_id", UUID.class),
              rs.getString("name"),
              rs.getString("description"),
              ProviderType.fromWireValue(rs.getString("kind")),
              rs.getString("base_url"),
              rs.getString("credential"),
              rs.getString("config"),
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

  private final JdbcClient jdbcClient;

  public ProviderRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  /** Owner-scoped ordered export snapshot. */
  public List<Provider> listAll(UUID ownerUserId) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + " from provider where owner_user_id = :ownerUserId order by name asc")
        .param("ownerUserId", ownerUserId)
        .query(ROW_MAPPER)
        .list();
  }

  public Provider getByName(UUID ownerUserId, String name) {
    return findOne(
        "select " + COLUMNS + " from provider where owner_user_id = :ownerUserId and name = :name",
        ownerUserId,
        name);
  }

  /** Returns the owner-scoped row and holds its lock through the enclosing transaction. */
  public Provider getByNameForUpdate(UUID ownerUserId, String name) {
    return findOne(
        "select "
            + COLUMNS
            + " from provider where owner_user_id = :ownerUserId and name = :name for update",
        ownerUserId,
        name);
  }

  /** Resolves a frozen owner-scoped Provider identity encoded in model requests. */
  public Provider getByFrozenKey(String frozenKey) {
    FrozenModelIdentity identity = FrozenModelIdentity.decode(frozenKey);
    return getById(identity.ownerUserId(), identity.assetId());
  }

  public Provider getById(UUID ownerUserId, UUID id) {
    return jdbcClient
        .sql("select " + COLUMNS + " from provider where owner_user_id = :ownerUserId and id = :id")
        .param("ownerUserId", ownerUserId)
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public boolean create(Provider provider) {
    return jdbcClient
            .sql(
                """
                insert into provider (
                    id, owner_user_id, name, description, kind, base_url, credential, config,
                    version
                ) values (
                    :id, :ownerUserId, :name, :description, :providerType, :baseUrl, :credential,
                    cast(:configJson as jsonb), 0
                )
                """)
            .param("id", provider.id())
            .param("ownerUserId", provider.ownerUserId())
            .param("name", provider.name())
            .param("description", provider.description())
            .param("providerType", provider.providerType().wireValue())
            .param("baseUrl", provider.baseUrl())
            .param("credential", provider.credential())
            .param("configJson", provider.configJson())
            .update()
        == 1;
  }

  /** Atomic CAS update scoped by owner and stable provider ID. */
  public boolean updateById(Provider provider, long expectedVersion) {
    return jdbcClient
            .sql(
                """
                update provider
                set description = :description, kind = :providerType,
                    base_url = :baseUrl, credential = :credential, config = cast(:configJson as jsonb),
                    updated_at = greatest(updated_at, current_timestamp), version = version + 1
                where owner_user_id = :ownerUserId and id = :id and version = :expectedVersion
                """)
            .param("description", provider.description())
            .param("providerType", provider.providerType().wireValue())
            .param("baseUrl", provider.baseUrl())
            .param("credential", provider.credential())
            .param("configJson", provider.configJson())
            .param("ownerUserId", provider.ownerUserId())
            .param("id", provider.id())
            .param("expectedVersion", expectedVersion)
            .update()
        == 1;
  }

  public boolean deleteById(UUID ownerUserId, UUID id, long expectedVersion) {
    return jdbcClient
            .sql(
                """
                delete from provider
                where owner_user_id = :ownerUserId and id = :id and version = :expectedVersion
                """)
            .param("ownerUserId", ownerUserId)
            .param("id", id)
            .param("expectedVersion", expectedVersion)
            .update()
        == 1;
  }

  private Provider findOne(String sql, UUID ownerUserId, String name) {
    return jdbcClient
        .sql(sql)
        .param("ownerUserId", ownerUserId)
        .param("name", name)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }
}
