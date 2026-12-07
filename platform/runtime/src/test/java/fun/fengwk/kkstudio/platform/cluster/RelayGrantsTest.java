package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/** Ensures daemon relay grants use the source owner's verified execution identity and route. */
class RelayGrantsTest {

  private static final UUID ACTOR = id("11111111-1111-1111-1111-111111111111");
  private static final UUID SPACE = id("22222222-2222-2222-2222-222222222222");
  private static final UUID SOURCE_ENV = id("33333333-3333-3333-3333-333333333333");
  private static final UUID TARGET_ENV = id("44444444-4444-4444-4444-444444444444");
  private static final UUID EXECUTION = id("55555555-5555-5555-5555-555555555555");
  private static final UUID INSTANCE = id("66666666-6666-6666-6666-666666666666");
  private static final UUID GENERATION = id("77777777-7777-7777-7777-777777777777");
  private static final String KEY =
      Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
  private static final String READY_DAEMON_SQL =
      """
      select daemon_instance_id, route_generation, daemon_public_key
        from environment_connection where environment_id=:id and status='READY'
         and lease_until > statement_timestamp()
      """;

  @Test
  void issuesGrantWithActorAndSpaceResolvedFromExecutionLookup() {
    Daemon source = daemon(SOURCE_ENV, GENERATION);
    Daemon target = daemon(TARGET_ENV, id("88888888-8888-8888-8888-888888888888"));
    JdbcClient jdbc = jdbcFor(source, target);
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(ACTOR, TARGET_ENV, SPACE)).thenReturn(true);
    Execution execution = execution();
    ExecutionLookup lookup =
        executionId -> executionId.equals(EXECUTION) ? Optional.of(execution) : Optional.empty();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    RelayGrants grants = grants(jdbc, access, lookup, ledger);

    ExecScope scope = scope(execution);
    var key =
        EnvOperationKey.newBuilder()
            .setKind(EnvOperationKey.Kind.EXEC)
            .setOperationId(scope.operationId().toString())
            .setSourceExecutionId(EXECUTION.toString())
            .setTurnId(execution.turnId().toString())
            .build();
    when(ledger.authorized(scope.operationId()))
        .thenReturn(
            Optional.of(
                new PostgresqlEnvOperationLedger.Operation(
                    key, SOURCE_ENV, null, TARGET_ENV, INSTANCE, null, null)));
    Issued issued = grants.issueDaemon(EXECUTION, source, TARGET_ENV, scope);

    assertNotNull(issued);
    Grant grant =
        grants.reserve(issued.ticketRef(), TARGET_ENV, new DaemonSource(source, EXECUTION));
    assertNotNull(grant);
    assertEquals(ACTOR, grant.userId());
    assertEquals(SPACE, grant.spaceId());
    assertEquals(scope, grant.execScope());
    assertEquals(target, issued.target());
    assertTrue(grants.allowed(grant));
    when(ledger.authorized(scope.operationId())).thenReturn(Optional.empty());
    // Current access and the source handle can stay valid; this old relay must still be denied.
    assertFalse(grants.allowed(grant));
    assertNull(grants.issueDaemon(EXECUTION, source, TARGET_ENV, scope));
  }

  @Test
  void failsClosedWhenExecutionIsInactive() {
    JdbcClient jdbc = mock(JdbcClient.class);
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    RelayGrants grants =
        grants(jdbc, access, id -> Optional.empty(), mock(PostgresqlEnvOperationLedger.class));

    assertNull(
        grants.issueDaemon(
            EXECUTION, daemon(SOURCE_ENV, GENERATION), TARGET_ENV, scope(execution())));
  }

  @Test
  void failsClosedWhenExecutionDaemonGenerationDoesNotMatchCurrentRoute() {
    Daemon current = daemon(SOURCE_ENV, GENERATION);
    Daemon stale = daemon(SOURCE_ENV, id("99999999-9999-9999-9999-999999999999"));
    JdbcClient jdbc =
        jdbcFor(current, daemon(TARGET_ENV, id("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")));
    ChatSpaceAccess access = mock(ChatSpaceAccess.class);
    when(access.canUseEnv(ACTOR, TARGET_ENV, SPACE)).thenReturn(true);
    Execution execution = execution();
    ExecutionLookup lookup = executionId -> Optional.of(execution);
    RelayGrants grants = grants(jdbc, access, lookup, mock(PostgresqlEnvOperationLedger.class));

    assertNull(grants.issueDaemon(EXECUTION, stale, TARGET_ENV, scope(execution)));
  }

  private static RelayGrants grants(
      JdbcClient jdbc,
      ChatSpaceAccess access,
      ExecutionLookup lookup,
      PostgresqlEnvOperationLedger ledger) {
    return new RelayGrants(
        jdbc,
        access,
        lookup,
        Clock.fixed(Instant.parse("2026-08-30T10:00:00Z"), ZoneOffset.UTC),
        mock(TempRelayAuthorization.class),
        ledger);
  }

  private static JdbcClient jdbcFor(Daemon source, Daemon target) {
    JdbcClient jdbc = mock(JdbcClient.class);
    JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
    JdbcClient.StatementSpec sourceStatement = mock(JdbcClient.StatementSpec.class);
    JdbcClient.StatementSpec targetStatement = mock(JdbcClient.StatementSpec.class);
    JdbcClient.MappedQuerySpec<Daemon> sourceQuery = mock(JdbcClient.MappedQuerySpec.class);
    JdbcClient.MappedQuerySpec<Daemon> targetQuery = mock(JdbcClient.MappedQuerySpec.class);
    when(jdbc.sql(READY_DAEMON_SQL)).thenReturn(statement);
    when(statement.param("id", SOURCE_ENV)).thenReturn(sourceStatement);
    when(statement.param("id", TARGET_ENV)).thenReturn(targetStatement);
    when(sourceStatement.query(any(RowMapper.class))).thenReturn(sourceQuery);
    when(targetStatement.query(any(RowMapper.class))).thenReturn(targetQuery);
    when(sourceQuery.optional()).thenReturn(Optional.of(source));
    when(targetQuery.optional()).thenReturn(Optional.of(target));
    return jdbc;
  }

  private static Execution execution() {
    return new Execution(
        UUID.randomUUID(), ACTOR, UUID.randomUUID(), UUID.randomUUID(), SPACE, SOURCE_ENV, "/work");
  }

  private static ExecScope scope(Execution execution) {
    return new ExecScope(EXECUTION, execution.turnId(), UUID.randomUUID(), "/work", 1L);
  }

  private static Daemon daemon(UUID environment, UUID generation) {
    return new Daemon(environment, INSTANCE, generation, KEY);
  }

  private static UUID id(String value) {
    return UUID.fromString(value);
  }
}
