package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

class ExecutionEnvironmentCopyPostgresTest {
  @Test
  void persistsNotStartedWhenWriterRejectsAndReaderRevocationFails() {
    var store = resetStore();
    EnvironmentId local = EnvironmentId.of(nextId());
    EnvironmentId from = EnvironmentId.of(nextId());
    EnvironmentId to = EnvironmentId.of(nextId());
    for (var environment : List.of(local, from, to)) {
      seedEnvironment(environment.value());
    }
    Long run = nextId();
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
    var access = mock(SpaceAccess.class);
    var session =
        store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow().sessionId());
    var execution =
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
    var ledger =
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
    var grants = mock(RelayGrants.class);
    String publicKey = RelayTypes.encodePublicKey(new byte[32]);
    var writer = new Daemon(to.value(), UUID.randomUUID(), UUID.randomUUID(), publicKey);
    when(grants.readyDaemon(to.value())).thenReturn(writer);
    var reader = new RelayGrants.Target(from.value(), UUID.randomUUID(), publicKey, null);
    when(grants.issueCopyDaemon(eq(from.value()), any(CopyScope.class))).thenReturn(reader);
    when(grants.issueCopyDaemon(eq(to.value()), any(CopyScope.class))).thenReturn(null);
    var cleanupFailure =
        DomainException.unavailable("DAEMON_GRANT_UNAVAILABLE", "test revoke failed");
    doThrow(cleanupFailure)
        .when(grants)
        .revokeOperation(eq(reader), eq(run), any(Long.class), eq("file"));
    var copy =
        new ExecutionEnvironmentCopy(
            ledger,
            grants,
            HarnessJson.STRICT_DECIMAL,
            access,
            clock,
            registry,
            new DataSourceTransactionManager(dataSource));
    var requestKey = UUID.randomUUID();

    assertSame(
        cleanupFailure,
        assertThrows(
            DomainException.class,
            () ->
                copy.execute(
                    execution,
                    run,
                    List.of(
                        "start",
                        requestKey.toString(),
                        from.toString(),
                        to.toString(),
                        "/source",
                        "/target"),
                    "test")));

    var operation = ledger.findByRequest(run, requestKey).orElseThrow();
    assertEquals("NOT_STARTED", operation.outcome());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.readSnapshot(
            tx -> tx.exits().find(operation.key().getOperationId()).orElseThrow().state()));
  }
}
