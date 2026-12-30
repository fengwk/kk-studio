package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.connectEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

class ExecutionEnvironmentCopyPostgresTest {
  private final EnvironmentId local = EnvironmentId.of(nextId());
  private final EnvironmentId from = EnvironmentId.of(nextId());
  private final EnvironmentId to = EnvironmentId.of(nextId());
  private final Long run = nextId();
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final RelayGrants grants = mock(RelayGrants.class);
  private final String publicKey = RelayTypes.encodePublicKey(new byte[32]);
  private final RelayGrants.Target reader =
      new RelayGrants.Target(from.value(), UUID.randomUUID(), publicKey, null);
  private HarnessStore store;
  private Execution execution;
  private PostgresqlEnvOperationLedger ledger;
  private ExecutionEnvironmentCopy copy;
  private ExecutionEnvironmentExec exec;

  @BeforeEach
  void setUp() {
    store = resetStore();
    for (var environment : List.of(local, from, to)) {
      seedEnvironment(environment.value());
    }
    var seed = seedLocalTurn(store, local, run);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          ExecutionExitLedger.register(
              tx,
              run,
              seed.threadId(),
              run,
              1,
              UUID.randomUUID(),
              ExecutionExitKind.LOCAL_EXECUTION,
              null,
              local,
              seed.start());
          return null;
        });
    var driver = spy(new FakeAgentDriver("local"));
    doReturn(Optional.of(new DriverExecution(run, seed.start(), false, List.of())))
        .when(driver)
        .liveExecution(any(), any());
    var drivers = new DriverRegistry(driver);
    var dataSource = jdbc().getDataSource();
    var session =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().sessionId());
    execution =
        new Execution(
            seed.controlId(),
            seed.actor(),
            session,
            session,
            seed.threadId(),
            nextId(),
            local.value(),
            "/fixture",
            null);
    when(access.canUseEnv(seed.actor(), from.value(), execution.space())).thenReturn(true);
    when(access.canUseEnv(seed.actor(), to.value(), execution.space())).thenReturn(true);
    ledger =
        new PostgresqlEnvOperationLedger(
            store, JdbcClient.create(dataSource), () -> drivers, access);
    var clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
    var registry = mock(EnvironmentRegistry.class);
    var ready =
        new EnvironmentConnection(
            UUID.randomUUID(),
            UUID.randomUUID(),
            LiveEnvironmentStatus.READY,
            new DaemonReadyMetadata(
                "1.0.0",
                new DaemonHostInfo(
                    DaemonOperatingSystem.LINUX, "UTC", "test", "/home/test", "/tmp", "amd64")),
            List.of(),
            clock.instant(),
            clock.instant().plusSeconds(60),
            List.of("file"));
    when(registry.find(from)).thenReturn(Optional.of(ready));
    when(registry.find(to)).thenReturn(Optional.of(ready));
    when(registry.find(local)).thenReturn(Optional.of(ready));
    var writer = new Daemon(to.value(), UUID.randomUUID(), UUID.randomUUID(), publicKey);
    when(grants.readyDaemon(to.value())).thenReturn(writer);
    var service =
        new EnvironmentExecutionService(
            ledger,
            grants,
            HarnessJson.STRICT_DECIMAL,
            access,
            clock,
            registry,
            new DataSourceTransactionManager(dataSource));
    copy = new ExecutionEnvironmentCopy(service, HarnessJson.STRICT_DECIMAL);
    exec = new ExecutionEnvironmentExec(service, HarnessJson.STRICT_DECIMAL);
  }

  @Test
  void persistsNotStartedWhenWriterRejectsAndReaderRevocationFails() {
    when(grants.issueCopyDaemon(eq(from.value()), any(CopyScope.class))).thenReturn(reader);
    when(grants.issueCopyDaemon(eq(to.value()), any(CopyScope.class))).thenReturn(null);
    var cleanupFailure =
        DomainException.unavailable("DAEMON_GRANT_UNAVAILABLE", "test revoke failed");
    doThrow(cleanupFailure)
        .when(grants)
        .revokeOperation(eq(reader), eq(run), any(Long.class), eq("file"));
    var requestKey = UUID.randomUUID();

    assertSame(
        cleanupFailure,
        assertThrows(
            DomainException.class,
            () ->
                copy.execute(
                    new ExecutionRequest(
                        execution,
                        run,
                        List.of(
                            "start",
                            requestKey.toString(),
                            from.toString(),
                            to.toString(),
                            "/source",
                            "/target"),
                        "test",
                        null,
                        () -> true))));

    var operation = ledger.findByRequest(run, requestKey).orElseThrow();
    assertEquals("NOT_STARTED", operation.outcome());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(
            tx -> tx.exits().find(operation.key().getOperationId()).orElseThrow().state()));
  }

  @Test
  void localPublishRechecksBothEndpointsAndExpiresWithoutAssumingNonExecution() {
    var writer = new Daemon(local.value(), UUID.randomUUID(), UUID.randomUUID(), publicKey);
    connectEnvironment(local, UUID.randomUUID(), writer.instanceId(), UUID.randomUUID());
    when(grants.readyDaemon(local.value())).thenReturn(writer);
    when(access.canUseEnv(execution.actor(), local.value(), execution.space())).thenReturn(true);
    var key = UUID.randomUUID();
    var endpoints =
        List.of(
            new Asset(AssetKind.ENVIRONMENT, from.value()),
            new Asset(AssetKind.ENVIRONMENT, local.value()));
    when(access.lockUse(execution.actor(), execution.space(), endpoints, false))
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              assertEquals(
                  "read committed",
                  jdbc().queryForObject("show transaction_isolation", String.class));
              return List.of();
            });
    when(grants.issueCopyDaemon(eq(from.value()), any(CopyScope.class)))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              CopyScope scope = call.getArgument(1);
              assertEquals(
                  ledger.findByRequest(run, key).orElseThrow().key().getOperationId(),
                  scope.operationId());
              return reader;
            });
    var start =
        List.of("start", key.toString(), from.toString(), local.toString(), "/source", "/target");
    var result =
        HarnessJson.STRICT_DECIMAL.readTree(
            copy.execute(new ExecutionRequest(execution, run, start, "test", null, () -> true))
                .getResultJson());
    assertTrue(result.path("write").isNull());
    long id = ledger.findByRequest(run, key).orElseThrow().key().getOperationId();
    assertEquals(Long.toString(id), result.path("operationId").asString());
    var publish = List.of("publish-local", Long.toString(id));
    assertTrue(
        HarnessJson.STRICT_DECIMAL
            .readTree(
                copy.execute(
                        new ExecutionRequest(execution, run, publish, "test", null, () -> true))
                    .getResultJson())
            .path("authorized")
            .asBoolean());
    jdbc()
        .update(
            "update harness_execution_exit set created_at=statement_timestamp() - interval '31 minutes' where execution_id=?",
            id);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        copy.execute(new ExecutionRequest(execution, run, publish, "test", null, () -> true))
            .getErrorCode());
    verify(access, times(3)).lockUse(execution.actor(), execution.space(), endpoints, false);
    assertNull(ledger.find(id).orElseThrow().outcome());
  }

  @Test
  void execReceiptRequiresOriginalKindAndControlAfterIssuance() {
    var key = UUID.randomUUID();
    when(grants.issueExec(eq(run), eq(to.value()), any(Long.class), eq("/work")))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertEquals(
                  ledger.findByRequest(run, key).orElseThrow().key().getOperationId(),
                  (Long) call.getArgument(2));
              var target = grants.readyDaemon(to.value());
              return new RelayGrants.Target(to.value(), target.instanceId(), publicKey, null);
            });
    var start = List.of("start", key.toString(), to.toString(), "/work");
    assertTrue(
        exec.execute(new ExecutionRequest(execution, run, start, "test", null, () -> true))
            .hasResultJson());
    var receipt = List.of("not-started", key.toString());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        copy.receipt(local, run, execution.controlId(), receipt).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        exec.receipt(local, run, execution.controlId() + 1, receipt).getErrorCode());
    assertNull(ledger.findByRequest(run, key).orElseThrow().outcome());
    assertTrue(exec.receipt(local, run, execution.controlId(), receipt).hasResultJson());
    var status =
        exec.execute(
            new ExecutionRequest(
                execution, run, List.of("status", key.toString()), "test", null, () -> true));
    assertEquals(
        "NOT_STARTED",
        HarnessJson.STRICT_DECIMAL.readTree(status.getResultJson()).path("status").asString());
    var op = ledger.findByRequest(run, key).orElseThrow();
    verify(grants)
        .revokeOperation(to.value(), op.instance(), run, op.key().getOperationId(), "exec");
  }
}
