package fun.fengwk.kkstudio.platform.account;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.UUID;

/** Serializes a product's user-wide invariants before any space row is locked. */
@Component
public class StudioUserLock {
  public record Access(StudioRole role, boolean enabled) {}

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
  public boolean acquireEnabled(UUID userId) {
    return jdbc.sql("select disabled_at is null from studio_user where id = :id for update")
        .param("id", userId)
        .query(Boolean.class)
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
            "select role, disabled_at is null as enabled from studio_user where id = :id for share")
        .param("id", userId)
        .query(
            (rs, row) ->
                new Access(StudioRole.valueOf(rs.getString("role")), rs.getBoolean("enabled")))
        .optional()
        .orElse(null);
  }
}
