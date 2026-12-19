package fun.fengwk.kkstudio.platform.account;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Serializes a product's user-wide invariants before any space row is locked. */
@Component
public class StudioUserLock {
  public record Access(StudioRole role, boolean enabled, long authorizationEpoch) {}

  public record Availability(
      boolean disabled, @Nullable Instant reenabledAt, long authorizationEpoch) {
    public boolean excludes(Instant occurrence) {
      return disabled || reenabledAt != null && !occurrence.isAfter(reenabledAt);
    }
  }

  /** Freeze the last issued epoch while the participating account locks are held. */
  @Transactional(propagation = Propagation.MANDATORY)
  public long currentAuthorizationEpoch() {
    return jdbc.sql("select coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0)")
        .query(Long.class)
        .single();
  }

  /** Reads users in UUID order. Missing participants cannot authorize an admission. */
  public Availability availability(Set<UUID> ids, boolean lock) {
    return jdbc.sql(
            "select count(*) <> :expected or bool_or(disabled_at is not null) as disabled,"
                + " max(reenabled_at) as reenabled_at, max(authorization_epoch) as authorization_epoch from ("
                + " select disabled_at, reenabled_at, authorization_epoch from studio_user where id in (:ids)"
                + " order by id"
                + (lock ? " for share" : "")
                + ") users")
        .param("ids", ids)
        .param("expected", ids.size())
        .query(
            (rs, row) -> {
              var recovered = rs.getTimestamp("reenabled_at");
              return new Availability(
                  rs.getBoolean("disabled"),
                  recovered == null ? null : recovered.toInstant(),
                  rs.getLong("authorization_epoch"));
            })
        .single();
  }

  private final JdbcClient jdbc;

  public StudioUserLock(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void acquire(UUID userId) {
    jdbc.sql("select id from studio_user where id = :id for update")
        .param("id", userId)
        .query(UUID.class)
        .optional()
        .orElseThrow(() -> DomainException.notFound("user"));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean shareEnabled(UUID userId) {
    return jdbc.sql("select disabled_at is null from studio_user where id = :id for share")
        .param("id", userId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public @Nullable Access shareAccess(UUID userId) {
    return jdbc.sql(
            "select role, disabled_at is null as enabled, authorization_epoch from studio_user where id = :id for share")
        .param("id", userId)
        .query(
            (rs, row) ->
                new Access(
                    StudioRole.valueOf(rs.getString("role")),
                    rs.getBoolean("enabled"),
                    rs.getLong("authorization_epoch")))
        .optional()
        .orElse(null);
  }
}
