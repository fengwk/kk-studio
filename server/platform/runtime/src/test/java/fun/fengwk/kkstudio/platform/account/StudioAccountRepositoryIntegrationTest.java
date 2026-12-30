package fun.fengwk.kkstudio.platform.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Repository SQL and row mapping are verified against PostgreSQL, including account/session state.
 */
class StudioAccountRepositoryIntegrationTest {
  private JdbcClient jdbc;
  private StudioAccountRepository repository;
  private StudioUserLock userLock;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
    }
    jdbc =
        JdbcClient.create(
            new SimpleDriverDataSource(
                new Driver(),
                PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
                PostgresSchemaSupport.POSTGRES.getUsername(),
                PostgresSchemaSupport.POSTGRES.getPassword()));
    repository = new StudioAccountRepository(jdbc);
    userLock = new StudioUserLock(jdbc);
  }

  private static byte[] tokenHash(byte[] value) {
    return Arrays.copyOf(value, 32);
  }

  @Test
  void grantEligibilityBatchesAccountAndUnexpiredBrowserSessionState() {
    Long browser = TestIds.next();
    Long disabled = TestIds.next();
    Long nonBrowser = TestIds.next();
    Long missing = TestIds.next();
    repository.create(browser, "browser", "hash", StudioRole.USER);
    repository.create(disabled, "disabled", "hash", StudioRole.USER);
    repository.create(nonBrowser, "nonbrowser", "hash", StudioRole.USER);
    byte[] activeHash = HexFormat.of().parseHex("ab".repeat(32));
    byte[] expiredHash = HexFormat.of().parseHex("cd".repeat(32));
    repository.session(activeHash, browser);
    repository.session(expiredHash, browser);
    jdbc.sql(
            "update user_login_session set expires_at = current_timestamp - interval '1 day' where token_hash = :hash")
        .param("hash", HexFormat.of().formatHex(expiredHash))
        .update();
    repository.session(HexFormat.of().parseHex("ef".repeat(32)), disabled);
    repository.save(disabled, "disabled", null, StudioRole.USER, false);
    repository.session(HexFormat.of().parseHex("12".repeat(32)), nonBrowser);
    var accounts =
        new StudioAccountService(
            repository,
            mock(NotificationBus.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    var actual =
        accounts.grantEligibility(
            List.of(browser, disabled, nonBrowser, missing), Set.of(browser, disabled));

    assertEquals(
        Map.of(
            browser,
                new StudioAccountService.GrantEligibility(
                    true, Set.of(StudioSessionDigest.loginSessionId(activeHash))),
            disabled, new StudioAccountService.GrantEligibility(false, Set.of()),
            nonBrowser, new StudioAccountService.GrantEligibility(true, Set.of())),
        actual);
    assertEquals(
        new StudioAccountService.GrantEligibility(true, Set.of()),
        accounts.grantEligibility(List.of(browser), Set.of()).get(browser));
  }

  @Test
  void accountRowsRoundTripAndReflectDisableAndUpdate() {
    Long id = TestIds.next();
    repository.create(id, "alice", "hash-1", StudioRole.ADMIN);

    StudioAccountRepository.User created = repository.byUsername("alice").orElseThrow();
    assertEquals(id, created.id());
    assertEquals("hash-1", created.passwordHash());
    assertEquals(StudioRole.ADMIN, created.role());
    assertTrue(created.enabled());
    assertTrue(repository.list().contains(created));

    repository.save(id, "alice.2", "hash-2", StudioRole.USER, false);

    StudioAccountRepository.User updated = repository.byId(id).orElseThrow();
    assertEquals("alice.2", updated.username());
    assertEquals("hash-2", updated.passwordHash());
    assertEquals(StudioRole.USER, updated.role());
    assertFalse(updated.enabled());
    assertTrue(repository.byUsername("alice").isEmpty());
  }

  @Test
  void restorationTimestampChangesOnlyOnDisabledToEnabledTransition() {
    Long id = TestIds.next();
    repository.create(id, "alice", "hash", StudioRole.USER);
    repository.save(id, "alice", null, StudioRole.USER, true);
    assertNull(reenabledAt(id));
    assertEquals(0, userLock.availability(Set.of(id), false).authorizationEpoch());
    repository.save(id, "alice", null, StudioRole.USER, false);
    long first = userLock.availability(Set.of(id), false).authorizationEpoch();
    assertTrue(first > 0);
    assertNull(reenabledAt(id));

    var before =
        jdbc.sql("select date_trunc('milliseconds', statement_timestamp())")
            .query(OffsetDateTime.class)
            .single();
    repository.save(id, "alice", null, StudioRole.USER, true);
    var after =
        jdbc.sql("select date_trunc('milliseconds', statement_timestamp())")
            .query(OffsetDateTime.class)
            .single();
    var restored = reenabledAt(id);
    assertTrue(!restored.isBefore(before) && !restored.isAfter(after));

    // Simulate clock rollback: even two restores in the same millisecond must fence old leases.
    var prior = restored.plusDays(1);
    jdbc.sql("update user_account set reenabled_at=:prior where id=:id")
        .param("prior", prior)
        .param("id", id)
        .update();
    repository.save(id, "alice-renamed", null, StudioRole.USER, true);
    assertEquals(first, userLock.availability(Set.of(id), false).authorizationEpoch());
    repository.save(id, "alice-renamed", null, StudioRole.USER, false);
    long second = userLock.availability(Set.of(id), false).authorizationEpoch();
    assertTrue(second > first);
    repository.save(id, "alice-renamed", null, StudioRole.USER, false);
    assertEquals(prior, reenabledAt(id));
    repository.save(id, "alice-renamed", null, StudioRole.USER, true);
    assertTrue(repository.byId(id).orElseThrow().enabled());
    assertEquals(second, userLock.availability(Set.of(id), false).authorizationEpoch());
    assertTrue(reenabledAt(id).isBefore(prior));
  }

  private OffsetDateTime reenabledAt(Long id) {
    return jdbc.sql("select reenabled_at from user_account where id=:id")
        .param("id", id)
        .query((rs, row) -> rs.getObject(1, OffsetDateTime.class))
        .list()
        .getFirst();
  }

  @Test
  void sharedUserAccessReadsEnabledAndEpochAndTreatsMissingAsAbsent() {
    Long enabledId = TestIds.next();
    Long disabledId = TestIds.next();
    repository.create(enabledId, "enabled", "hash", StudioRole.ADMIN);
    repository.create(disabledId, "disabled", "hash", StudioRole.USER);
    repository.save(disabledId, "disabled", null, StudioRole.USER, false);

    assertFalse(userLock.availability(Set.of(enabledId), true).disabled());
    assertTrue(userLock.availability(Set.of(enabledId, TestIds.next()), true).disabled());
    assertTrue(userLock.availability(Set.of(enabledId, disabledId), true).disabled());
    assertTrue(userLock.shareEnabled(enabledId));
    assertFalse(userLock.shareEnabled(disabledId));
    assertFalse(userLock.shareEnabled(TestIds.next()));
    assertEquals(new StudioUserLock.Access(true, 0), userLock.shareAccess(enabledId));
    assertEquals(
        new StudioUserLock.Access(
            false, userLock.availability(Set.of(disabledId), false).authorizationEpoch()),
        userLock.shareAccess(disabledId));
    assertNull(userLock.shareAccess(TestIds.next()));
  }

  @Test
  void rowLocksAndEnabledAdminCountMatchPersistedAccountState() {
    long initialCount = repository.countEnabledAdmins();
    Long adminId = TestIds.next();
    Long disabledAdminId = TestIds.next();
    Long userId = TestIds.next();
    repository.create(adminId, "admin", "hash", StudioRole.ADMIN);
    repository.create(disabledAdminId, "disabled", "hash", StudioRole.ADMIN);
    repository.create(userId, "user", "hash", StudioRole.USER);
    repository.save(disabledAdminId, "disabled", null, StudioRole.ADMIN, false);

    assertEquals(adminId, repository.lockById(adminId).orElseThrow().id());
    assertTrue(repository.lockById(TestIds.next()).isEmpty());
    assertEquals(initialCount + 1, repository.countEnabledAdmins());

    repository.lockAdminMutations();

    repository.save(adminId, "admin", null, StudioRole.ADMIN, false);
    assertEquals(initialCount, repository.countEnabledAdmins());
  }

  @Test
  void sessionsAreBoundToEnabledUsersAndDeletionOperationsAreScoped() {
    Long firstUser = TestIds.next();
    Long secondUser = TestIds.next();
    repository.create(firstUser, "first", "hash", StudioRole.USER);
    repository.create(secondUser, "second", "hash", StudioRole.USER);
    byte[] firstToken = tokenHash(new byte[] {1, 2, 3});
    byte[] secondToken = tokenHash(new byte[] {4, 5, 6});
    byte[] otherUserToken = tokenHash(new byte[] {7, 8, 9});
    repository.session(firstToken, firstUser);
    repository.session(secondToken, firstUser);
    repository.session(otherUserToken, secondUser);

    assertEquals(firstUser, repository.sessionPrincipal(firstToken).orElseThrow().id());
    repository.deleteSessionsExcept(firstUser, firstToken);
    assertTrue(repository.sessionPrincipal(secondToken).isEmpty());
    assertTrue(repository.sessionPrincipal(otherUserToken).isPresent());
    repository.deleteSession(firstToken);
    assertTrue(repository.sessionPrincipal(firstToken).isEmpty());

    repository.session(firstToken, firstUser);
    repository.deleteSessions(firstUser);
    assertTrue(repository.sessionPrincipal(firstToken).isEmpty());
    assertTrue(repository.sessionPrincipal(otherUserToken).isPresent());
  }

  @Test
  void activeLoginSessionIdsIncludeOnlyUnexpiredSessionsForEnabledAccount() throws SQLException {
    Long userId = TestIds.next();
    Long disabledUserId = TestIds.next();
    repository.create(userId, "active-user", "hash", StudioRole.USER);
    repository.create(disabledUserId, "disabled-user", "hash", StudioRole.USER);
    byte[] activeHash = new byte[32];
    byte[] expiredHash = new byte[32];
    byte[] disabledHash = new byte[32];
    activeHash[0] = 1;
    expiredHash[0] = 2;
    disabledHash[0] = 3;
    repository.session(activeHash, userId);
    repository.session(expiredHash, userId);
    repository.session(disabledHash, disabledUserId);
    repository.save(disabledUserId, "disabled-user", null, StudioRole.USER, false);
    try (Connection connection = PostgresSchemaSupport.newConnection();
        var statement =
            connection.prepareStatement(
                "update user_login_session set expires_at = current_timestamp - interval '1 second' where token_hash = ?")) {
      statement.setString(1, HexFormat.of().formatHex(expiredHash));
      statement.executeUpdate();
    }
    StudioAccountService service =
        new StudioAccountService(
            repository,
            mock(NotificationBus.class),
            mock(ApplicationEventPublisher.class),
            TestIds.generator());

    assertEquals(
        Set.of(new StudioSessionDigest(HexFormat.of().formatHex(activeHash)).loginSessionId()),
        service.activeLoginSessionIds(userId));
    assertTrue(service.activeLoginSessionIds(disabledUserId).isEmpty());
    assertTrue(service.activeLoginSessionIds(TestIds.next()).isEmpty());
  }

  @Test
  void expiredSessionsAreDeletedWithoutAffectingOtherUsers() throws SQLException {
    Long userId = TestIds.next();
    Long otherId = TestIds.next();
    repository.create(userId, "alice", "hash", StudioRole.USER);
    repository.create(otherId, "bob", "hash", StudioRole.USER);
    byte[] expired = tokenHash(new byte[] {10});
    byte[] active = tokenHash(new byte[] {11});
    byte[] other = tokenHash(new byte[] {12});
    byte[] otherExpired = tokenHash(new byte[] {13});
    repository.session(otherExpired, otherId);
    repository.session(expired, userId);
    repository.session(active, userId);
    repository.session(other, otherId);
    try (Connection connection = PostgresSchemaSupport.newConnection();
        var statement =
            connection.prepareStatement(
                "update user_login_session set expires_at = current_timestamp - interval '1 second' where token_hash = ?")) {
      for (byte[] hash : new byte[][] {expired, otherExpired}) {
        statement.setString(1, HexFormat.of().formatHex(hash));
        assertTrue(statement.executeUpdate() == 1);
      }
    }

    repository.deleteExpired(userId);

    assertTrue(repository.sessionPrincipal(expired).isEmpty());
    assertTrue(repository.sessionPrincipal(active).isPresent());
    assertTrue(repository.sessionPrincipal(other).isPresent());
    try (Connection connection = PostgresSchemaSupport.newConnection();
        var statement =
            connection.prepareStatement(
                "select exists(select 1 from user_login_session where token_hash = ?)")) {
      for (byte[] hash : new byte[][] {expired, active, otherExpired}) {
        statement.setString(1, HexFormat.of().formatHex(hash));
        try (var rows = statement.executeQuery()) {
          assertTrue(rows.next());
          assertTrue(rows.getBoolean(1) == (hash != expired));
        }
      }
    }
  }
}
