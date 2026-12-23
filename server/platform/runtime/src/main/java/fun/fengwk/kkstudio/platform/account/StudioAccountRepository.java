package fun.fengwk.kkstudio.platform.account;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.account.dto.StudioRole;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
class StudioAccountRepository {
  private static final String USER_COLUMNS =
      """
      id, username, password_hash, role, disabled_at is null as enabled, created_at
      """;

  private final JdbcClient jdbc;

  StudioAccountRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  record User(
      UUID id,
      String username,
      String passwordHash,
      StudioRole role,
      boolean enabled,
      Instant createdAt) {}

  Optional<User> byUsername(String username) {
    return jdbc.sql(
            """
        select %s
        from studio_user
        where username = :username
        """
                .formatted(USER_COLUMNS))
        .param("username", username)
        .query(this::map)
        .optional();
  }

  Optional<User> lockById(UUID id) {
    return jdbc.sql(
            """
        select %s
        from studio_user
        where id = :id
        for update
        """
                .formatted(USER_COLUMNS))
        .param("id", id)
        .query(this::map)
        .optional();
  }

  Optional<User> byId(UUID id) {
    return jdbc.sql(
            """
        select %s
        from studio_user
        where id = :id
        """
                .formatted(USER_COLUMNS))
        .param("id", id)
        .query(this::map)
        .optional();
  }

  List<User> list() {
    return jdbc.sql(
            """
        select %s
        from studio_user
        order by username
        """
                .formatted(USER_COLUMNS))
        .query(this::map)
        .list();
  }

  record Summary(UUID userId, String username, boolean enabled) {}

  List<Summary> summaries(List<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select id, username, disabled_at is null as enabled
        from studio_user
        where id in (:ids)
        """)
        .param("ids", ids)
        .query(
            (rs, row) ->
                new Summary(
                    rs.getObject("id", UUID.class),
                    rs.getString("username"),
                    rs.getBoolean("enabled")))
        .list();
  }

  private User map(ResultSet rs, int row) throws SQLException {
    return new User(
        rs.getObject("id", UUID.class),
        rs.getString("username"),
        rs.getString("password_hash"),
        StudioRole.valueOf(rs.getString("role")),
        rs.getBoolean("enabled"),
        rs.getTimestamp("created_at").toInstant());
  }

  void lockAdminMutations() {
    jdbc.sql("select pg_advisory_xact_lock(130, 1)").query().singleRow();
  }

  boolean hasUsers() {
    return jdbc.sql("select exists (select 1 from studio_user)").query(Boolean.class).single();
  }

  long countEnabledAdmins() {
    return jdbc.sql(
            """
            select count(*)
            from studio_user
            where role = 'ADMIN' and disabled_at is null
            """)
        .query(Long.class)
        .single();
  }

  void create(UUID id, String username, String hash, StudioRole role) {
    jdbc.sql(
            """
            insert into studio_user (id, username, password_hash, role)
            values (:id, :username, :hash, :role)
            """)
        .param("id", id)
        .param("username", username)
        .param("hash", hash)
        .param("role", role.name())
        .update();
  }

  void save(UUID id, String username, String hash, StudioRole role, Boolean enabled) {
    jdbc.sql(
            """
            update studio_user
            set username = :username,
                password_hash = coalesce(:hash, password_hash),
                role = :role,
                authorization_epoch = case when not :enabled and disabled_at is null
                                           then nextval('studio_authorization_epoch')
                                           else authorization_epoch end,
                reenabled_at = case when :enabled and disabled_at is not null
                                    then date_trunc('milliseconds', statement_timestamp())
                                    else reenabled_at end,
                disabled_at = case when :enabled then null else coalesce(disabled_at, current_timestamp) end,
                updated_at = current_timestamp
            where id = :id
            """)
        .param("id", id)
        .param("username", username)
        .param("hash", hash)
        .param("role", role.name())
        .param("enabled", enabled)
        .update();
  }

  void session(byte[] tokenHash, UUID userId) {
    jdbc.sql(
            """
            insert into login_session (token_hash, user_id, expires_at)
            values (:hash, :user, current_timestamp + interval '30 days')
            """)
        .param("hash", HexFormat.of().formatHex(tokenHash))
        .param("user", userId)
        .update();
  }

  Optional<User> sessionPrincipal(byte[] tokenHash) {
    return jdbc.sql(
            """
            select %s
            from studio_user
            where disabled_at is null
              and id = (select user_id from login_session
                        where token_hash = :hash and expires_at > current_timestamp)
            """
                .formatted(USER_COLUMNS))
        .param("hash", HexFormat.of().formatHex(tokenHash))
        .query(this::map)
        .optional();
  }

  void deleteSession(byte[] hash) {
    jdbc.sql("delete from login_session where token_hash = :hash")
        .param("hash", HexFormat.of().formatHex(hash))
        .update();
  }

  List<byte[]> deleteSessionsExcept(UUID userId, byte[] tokenHash) {
    return jdbc.sql(
            """
            delete from login_session
            where user_id = :user and token_hash <> :hash
            returning token_hash
            """)
        .param("user", userId)
        .param("hash", HexFormat.of().formatHex(tokenHash))
        .query((rs, row) -> decodeTokenHash(rs.getString("token_hash")))
        .list();
  }

  List<byte[]> deleteSessions(UUID userId) {
    return jdbc.sql("delete from login_session where user_id = :user returning token_hash")
        .param("user", userId)
        .query((rs, row) -> decodeTokenHash(rs.getString("token_hash")))
        .list();
  }

  List<byte[]> activeSessionTokenHashes(UUID userId) {
    return jdbc.sql(
            """
            select s.token_hash
            from login_session s
            join studio_user u on u.id = s.user_id
            where s.user_id = :user
              and s.expires_at > current_timestamp
              and u.disabled_at is null
            """)
        .param("user", userId)
        .query((rs, row) -> decodeTokenHash(rs.getString("token_hash")))
        .list();
  }

  private static byte[] decodeTokenHash(String hash) {
    return hash == null ? null : HexFormat.of().parseHex(hash);
  }

  record GrantEligibilityRow(UUID userId, boolean enabled, byte[] tokenHash) {}

  List<GrantEligibilityRow> grantEligibility(List<UUID> users, Set<UUID> browserUsers) {
    if (users.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
        select u.id, u.disabled_at is null as enabled, s.token_hash
        from studio_user u
        left join login_session s on s.user_id = u.id
          and s.user_id = any (:browserUsers) and s.expires_at > current_timestamp
          and u.disabled_at is null
        where u.id in (:users)
        """)
        .param("users", users)
        .param("browserUsers", new SqlArrayValue("uuid", browserUsers.toArray()))
        .query(
            (rs, row) ->
                new GrantEligibilityRow(
                    rs.getObject("id", UUID.class),
                    rs.getBoolean("enabled"),
                    decodeTokenHash(rs.getString("token_hash"))))
        .list();
  }

  void deleteExpired(UUID userId) {
    jdbc.sql(
            """
            delete from login_session
            where user_id = :user and expires_at <= current_timestamp
            """)
        .param("user", userId)
        .update();
  }
}
