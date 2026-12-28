package fun.fengwk.kkstudio.platform.catalog.provider;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Owner-scoped JdbcClient repository for {@code provider}. */
@Repository
public class ProviderRepository {

  private static final String COLUMNS =
      "id, owner_user_id, name, description, kind, base_url, credential, "
          + "model_call_timeout_millis, model_call_idle_timeout_millis, http_retry_status_codes, "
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
              rs.getObject("model_call_timeout_millis", Long.class),
              rs.getObject("model_call_idle_timeout_millis", Long.class),
              readHttpRetryPolicy(rs),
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

  /**
   * Returns retry policy override only (never credentials) for a canonical Provider asset
   * reference.
   */
  public Optional<ModelHttpErrorPolicy> findHttpRetryPolicy(String providerRef) {
    UUID id = Uuids.parseCanonical(providerRef, "providerRef");
    return jdbcClient
        .sql("select http_retry_status_codes from provider where id = :id")
        .param("id", id)
        .query((rs, rowNum) -> Optional.ofNullable(readHttpRetryPolicy(rs)))
        .list()
        .stream()
        .findFirst()
        .orElseGet(Optional::empty);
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
                    id, owner_user_id, name, description, kind, base_url, credential,
                    model_call_timeout_millis, model_call_idle_timeout_millis, http_retry_status_codes,
                    version
                ) values (
                    :id, :ownerUserId, :name, :description, :providerType, :baseUrl, :credential,
                    :modelCallTimeoutMillis, :modelCallIdleTimeoutMillis, :httpRetryStatusCodes, 0
                )
                """)
            .param("id", provider.id())
            .param("ownerUserId", provider.ownerUserId())
            .param("name", provider.name())
            .param("description", provider.description())
            .param("providerType", provider.providerType().wireValue())
            .param("baseUrl", provider.baseUrl())
            .param("credential", provider.credential())
            .param("modelCallTimeoutMillis", provider.modelCallTimeoutMillis())
            .param("modelCallIdleTimeoutMillis", provider.modelCallIdleTimeoutMillis())
            .param("httpRetryStatusCodes", httpRetryStatusCodesParameter(provider))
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
                    base_url = :baseUrl, credential = :credential,
                    model_call_timeout_millis = :modelCallTimeoutMillis,
                    model_call_idle_timeout_millis = :modelCallIdleTimeoutMillis,
                    http_retry_status_codes = :httpRetryStatusCodes,
                    updated_at = greatest(updated_at, current_timestamp), version = version + 1
                where owner_user_id = :ownerUserId and id = :id and version = :expectedVersion
                """)
            .param("description", provider.description())
            .param("providerType", provider.providerType().wireValue())
            .param("baseUrl", provider.baseUrl())
            .param("credential", provider.credential())
            .param("modelCallTimeoutMillis", provider.modelCallTimeoutMillis())
            .param("modelCallIdleTimeoutMillis", provider.modelCallIdleTimeoutMillis())
            .param("httpRetryStatusCodes", httpRetryStatusCodesParameter(provider))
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

  private static @Nullable ModelHttpErrorPolicy readHttpRetryPolicy(ResultSet rs)
      throws SQLException {
    Array array = rs.getArray("http_retry_status_codes");
    if (array == null) {
      return null;
    }
    Object value = array.getArray();
    return new ModelHttpErrorPolicy(Arrays.asList((Integer[]) value));
  }

  private static @Nullable Object httpRetryStatusCodesParameter(Provider provider) {
    ModelHttpErrorPolicy policy = provider.httpRetryPolicy();
    if (policy == null) {
      return null;
    }
    return new SqlArrayValue("integer", policy.retryStatusCodes().toArray(Integer[]::new));
  }
}
