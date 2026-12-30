package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.GrantEligibility;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.DaemonGrantRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileCopyGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileUploadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.ReconcileSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

class RelayGrantsTest {

  private final List<RelayGrants> grantsToClose = new ArrayList<>();

  private static final Long ACTOR = nextId();
  private static final Long SPACE = nextId();
  private static final Long SOURCE_ENV = nextId();
  private static final Long TARGET_ENV = nextId();
  private static final Long EXECUTION = nextId();
  private static final Long TURN = nextId();
  private static final UUID INSTANCE = id("77777777-7777-7777-7777-777777777777");
  private static final UUID GENERATION = id("88888888-8888-8888-8888-888888888888");
  private static final Long OPERATION = nextId();
  private static final String KEY =
      Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
  private static final String READY_DAEMON_SQL =
      """
      select daemon_instance_id, route_generation, daemon_public_key
        from environment_connection where environment_id=:id and status='READY'
         and lease_until > statement_timestamp() and %s
      """
          .formatted(EnvironmentRouteOwnerSql.eligible("environment_connection"));

  @AfterEach
  void closeGrantLifecycleWorkers() {
    grantsToClose.forEach(RelayGrants::close);
  }

  @Test
  void execIssuesAcknowledgedScopedGrantAndTarget() throws Exception {
    Daemon source = daemon(SOURCE_ENV, GENERATION);
    Daemon target = daemon(TARGET_ENV, GENERATION);
    JdbcClient jdbc = jdbcFor(source, target);
    Execution execution = execution();
    ExecutionLookup lookup = id -> id.equals(EXECUTION) ? Optional.of(execution) : Optional.empty();
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    RegistryFixture fixture = registryFixture();
    RelayGrants grants = grants(jdbc, lookup, ledger, fixture);

    RelayGrants.Target result = grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work");

    assertNotNull(result);
    assertEquals(TARGET_ENV, result.environmentId());
    assertEquals(INSTANCE, result.daemonInstanceId());
    assertEquals(KEY, result.publicKey());
    assertEquals(SystemSettingsTestFixture.MUX.stunUrls(), result.p2p().stunUrls());
    verify(fixture.registry)
        .upsert(eq(EnvironmentId.of(TARGET_ENV)), eq(INSTANCE.toString()), any(), any());
    verify(fixture.environmentRegistry)
        .supportsReadyCapability(EnvironmentId.of(SOURCE_ENV), INSTANCE, "exec");
    verify(fixture.environmentRegistry)
        .supportsReadyCapability(EnvironmentId.of(TARGET_ENV), INSTANCE, "exec");
    Grant grant = fixture.grant;
    assertEquals(ByteString.copyFrom(new byte[32]), grant.getKey().getSubjectKey());
    assertEquals("exec", grant.getKey().getStreamType());
    assertEquals(OPERATION.toString(), grant.getKey().getReference());
    assertEquals(EXECUTION, ExecStreamGrant.parseFrom(grant.getParams()).getExecutionId());
    assertEquals("/work", ExecStreamGrant.parseFrom(grant.getParams()).getWorkdir());
  }

  @Test
  void copyIssuesOnePathScopedGrantForEachRemoteTarget() throws Exception {
    Daemon source = daemon(SOURCE_ENV, GENERATION);
    Daemon target = daemon(TARGET_ENV, GENERATION);
    JdbcClient jdbc = jdbcFor(source, target);
    Execution execution = execution();
    ExecutionLookup lookup = id -> id.equals(EXECUTION) ? Optional.of(execution) : Optional.empty();
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.COPY)));
    RegistryFixture fixture = registryFixture();
    RelayGrants grants = grants(jdbc, lookup, ledger, fixture);

    RelayGrants.Target result =
        grants.issueCopyDaemon(
            TARGET_ENV,
            new CopyScope(EXECUTION, TURN, OPERATION, "upload", "/to/file", SOURCE_ENV));

    assertNotNull(result);
    verify(fixture.environmentRegistry)
        .supportsReadyCapability(EnvironmentId.of(SOURCE_ENV), INSTANCE, "file");
    verify(fixture.environmentRegistry)
        .supportsReadyCapability(EnvironmentId.of(TARGET_ENV), INSTANCE, "file");
    Grant grant = fixture.grant;
    assertEquals("file", grant.getKey().getStreamType());
    FileStreamGrant file = FileStreamGrant.parseFrom(grant.getParams());
    assertEquals("/to/file", file.getCopy().getWritePath());
    assertEquals("", file.getCopy().getReadPath());
  }

  @Test
  void execDoesNotIssueWhenTargetLacksExecCapability() {
    Daemon source = daemon(SOURCE_ENV, GENERATION);
    Daemon target = daemon(TARGET_ENV, GENERATION);
    RegistryFixture fixture = registryFixture();
    when(fixture.environmentRegistry.supportsReadyCapability(
            EnvironmentId.of(TARGET_ENV), INSTANCE, "exec"))
        .thenReturn(false);
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    RelayGrants grants =
        grants(
            jdbcFor(source, target),
            id -> id.equals(EXECUTION) ? Optional.of(execution()) : Optional.empty(),
            ledger,
            fixture);

    assertNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));
    verify(fixture.registry, never()).upsert(any(), any(), any(), any());
  }

  @Test
  void copyDoesNotIssueWhenTargetLacksFileCapability() {
    Daemon source = daemon(SOURCE_ENV, GENERATION);
    Daemon target = daemon(TARGET_ENV, GENERATION);
    RegistryFixture fixture = registryFixture();
    when(fixture.environmentRegistry.supportsReadyCapability(
            EnvironmentId.of(TARGET_ENV), INSTANCE, "file"))
        .thenReturn(false);
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.COPY)));
    RelayGrants grants =
        grants(
            jdbcFor(source, target),
            id -> id.equals(EXECUTION) ? Optional.of(execution()) : Optional.empty(),
            ledger,
            fixture);

    RelayGrants.Target result =
        grants.issueCopyDaemon(
            TARGET_ENV,
            new CopyScope(EXECUTION, TURN, OPERATION, "upload", "/to/file", SOURCE_ENV));

    assertNull(result);
    verify(fixture.registry, never()).upsert(any(), any(), any(), any());
  }

  @Test
  void deniedOperationNeverReachesTheDaemonEvenWithActiveSource() {
    var fixture = registryFixture();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION)).thenReturn(Optional.empty());
    var grants =
        grants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            ignored -> Optional.of(execution()),
            ledger,
            fixture);

    assertNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));
    assertNull(
        grants.issueCopyDaemon(
            TARGET_ENV,
            new CopyScope(EXECUTION, TURN, OPERATION, "upload", "/to/file", SOURCE_ENV)));
    verify(ledger, times(2)).authorized(OPERATION);
    verify(fixture.registry, never()).upsert(any(), any(), any(), any());
  }

  @Test
  void lifecycleSweepRevokesGrantsWithoutWaitingForStatusCall() {
    RegistryFixture fixture = registryFixture();
    Execution execution = execution();
    AtomicReference<Boolean> active = new AtomicReference<>(true);
    ExecutionLookup lookup =
        id -> id.equals(EXECUTION) && active.get() ? Optional.of(execution) : Optional.empty();
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    RelayGrants grants =
        grants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            lookup,
            ledger,
            fixture);

    assertNotNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));
    active.set(false);
    grants.reconcileGrants();

    ArgumentCaptor<DaemonGrantRegistry.Owner> owner =
        ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(fixture.registry)
        .endExecutionOwner(
            eq(EnvironmentId.of(TARGET_ENV)), eq(INSTANCE.toString()), owner.capture());
    assertEquals(RelayGrants.executionHolder(EXECUTION), owner.getValue().holderId());
  }

  @Test
  void endedExecutionStopsRetryingAnUnavailableOwnerAfterItsDaemonLeaseIsGone() throws IOException {
    var fixture = registryFixture();
    var lookup = mock(ExecutionLookup.class);
    when(lookup.find(EXECUTION)).thenReturn(Optional.of(execution()));
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    var routes = mock(EnvironmentOwnerRoutes.class);
    var environment = EnvironmentId.of(TARGET_ENV);
    UUID originalOwner = UUID.randomUUID();
    when(routes.route(environment))
        .thenReturn(Optional.of(ClusterOwnerRoute.remote(originalOwner)));
    when(routes.hasLiveLease(environment, originalOwner, INSTANCE)).thenReturn(true, false);
    var rpc = mock(NodeRpc.class);
    when(rpc.call(eq(originalOwner), eq(DaemonGrantRpc.UPSERT), any(), any()))
        .thenReturn(new DaemonGrantRpc.Ack(true));
    when(rpc.call(eq(originalOwner), eq(DaemonGrantRpc.END_EXECUTION), any(), any()))
        .thenThrow(new IOException("owner unavailable"));
    var grants =
        new RelayGrants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            lookup,
            ledger,
            fixture.provider,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            routes,
            rpc,
            fixture.environmentRegistry,
            mock(EnvironmentRepository.class),
            fixture.notifications,
            new BrowserGrants(fixture.accounts, fixture.provider),
            fixture.accounts,
            Executors.newSingleThreadScheduledExecutor(),
            Duration.ofDays(1));
    try (grants) {
      assertNotNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));
      when(lookup.find(EXECUTION)).thenReturn(Optional.empty());
      grants.reconcileGrants(); // RPC unavailable, but the original connection can still recover.
      grants.reconcileGrants(); // No remaining lease for the original owner and Daemon.
      grants.reconcileGrants(); // Neither the ended execution nor the old RPC is revisited.
    }
    verify(lookup, times(4)).find(EXECUTION);
    verify(rpc).call(eq(originalOwner), eq(DaemonGrantRpc.UPSERT), any(), any());
    verify(rpc, times(2)).call(eq(originalOwner), eq(DaemonGrantRpc.END_EXECUTION), any(), any());
    verifyNoMoreInteractions(rpc);
  }

  @Test
  void executionEndingDuringAckRevokesOnlyTheIssuedRoute() {
    RegistryFixture fixture = registryFixture();
    ExecutionLookup lookup = mock(ExecutionLookup.class);
    when(lookup.find(EXECUTION)).thenReturn(Optional.of(execution()), Optional.empty());
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    var grants =
        grants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            lookup,
            ledger,
            fixture);

    assertNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));

    verify(fixture.registry)
        .endExecutionOwner(
            EnvironmentId.of(TARGET_ENV),
            INSTANCE.toString(),
            new DaemonGrantRegistry.Owner(ACTOR, null, RelayGrants.executionHolder(EXECUTION)));
    verify(fixture.registry, never()).entries();
    verify(fixture.registry, never()).reconcileSnapshot();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void operationRevokedDuringAckIsWithdrawnWithoutEndingTheExecution(boolean copy) {
    var fixture = registryFixture();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    var operation = registered(copy ? EnvOperationKey.Kind.COPY : EnvOperationKey.Kind.EXEC);
    // The source is still active, but the target loses eligibility while applying the grant.
    when(ledger.authorized(OPERATION))
        .thenAnswer(ignored -> fixture.grant == null ? Optional.of(operation) : Optional.empty());
    var active = execution();
    var grants =
        grants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            ignored -> Optional.of(active),
            ledger,
            fixture);

    var result =
        copy
            ? grants.issueCopyDaemon(
                TARGET_ENV,
                new CopyScope(EXECUTION, TURN, OPERATION, "upload", "/to/file", SOURCE_ENV))
            : grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work");

    assertNotNull(fixture.grant);
    assertNull(result);
    var owner = new DaemonGrantRegistry.Owner(ACTOR, null, RelayGrants.executionHolder(EXECUTION));
    String type = copy ? "file" : "exec";
    verify(fixture.registry)
        .revoke(
            eq(EnvironmentId.of(TARGET_ENV)),
            eq(INSTANCE.toString()),
            argThat(
                matches ->
                    matches.test(entry(owner, OPERATION, type, fixture.grant.getParams()))
                        && !matches.test(entry(owner, nextId(), type, fixture.grant.getParams()))));
    verify(fixture.registry, never()).endExecutionOwner(any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ownerStopsBothCopyGrantsWhenTheDestinationCannotBeVerified(boolean lookupFails) {
    RegistryFixture fixture = registryFixture();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    if (lookupFails) {
      when(ledger.authorized(OPERATION))
          .thenThrow(new IllegalStateException("database unavailable"));
    } else {
      when(ledger.authorized(OPERATION)).thenReturn(Optional.empty());
    }
    var owner = new DaemonGrantRegistry.Owner(ACTOR, null, RelayGrants.executionHolder(EXECUTION));
    var upload =
        entry(
            owner,
            OPERATION,
            "file",
            FileStreamGrant.newBuilder()
                .setCopy(
                    FileCopyGrant.newBuilder()
                        .setExecutionId(EXECUTION)
                        .setControlId(TURN)
                        .setWritePath("/to/file"))
                .build()
                .toByteString());
    var read =
        new DaemonGrantRegistry.Entry(
            EnvironmentId.of(SOURCE_ENV),
            INSTANCE.toString(),
            owner,
            upload.grant().toBuilder()
                .setParams(
                    FileStreamGrant.newBuilder()
                        .setCopy(
                            FileCopyGrant.newBuilder()
                                .setExecutionId(EXECUTION)
                                .setControlId(TURN)
                                .setReadPath("/from/file"))
                        .build()
                        .toByteString())
                .build());
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(new ReconcileSnapshot(List.of(read, upload), Set.of(ACTOR)));
    RelayGrants grants =
        grants(mock(JdbcClient.class), id -> Optional.of(execution()), ledger, fixture);

    grants.reconcileGrants();

    verify(fixture.registry).setHoldersPresent(Map.of(owner, false));
    verify(fixture.registry, never()).setHoldersPresent(Map.of(owner, true));
    verify(ledger).authorized(OPERATION);
    if (lookupFails) {
      verify(fixture.registry, never()).revoke(any(), any(), any());
    } else {
      verify(fixture.registry).revoke(eq(read.environmentId()), eq(read.daemonInstanceId()), any());
      verify(fixture.registry)
          .revoke(eq(upload.environmentId()), eq(upload.daemonInstanceId()), any());
    }
  }

  @Test
  void periodicAccountCheckFencesPendingOnlyUsersAndClearsTheFenceAfterRecovery() {
    RegistryFixture fixture = registryFixture();
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(new ReconcileSnapshot(List.of(), Set.of(ACTOR)));
    when(fixture.accounts.grantEligibility(List.of(ACTOR), Set.of()))
        .thenReturn(Map.of(ACTOR, new GrantEligibility(false, Set.of())))
        .thenThrow(new IllegalStateException("database unavailable"))
        .thenReturn(Map.of(ACTOR, new GrantEligibility(true, Set.of())));
    RelayGrants grants = accountGrants(fixture);

    grants.reconcileGrants();
    verify(fixture.registry).disableUser(ACTOR);
    grants.reconcileGrants();
    verify(fixture.registry, never()).enableUser(ACTOR);
    grants.reconcileGrants();
    verify(fixture.registry).enableUser(ACTOR);
  }

  @Test
  void accountRecheckBatchesTrackedAccountsWithoutBrowserSessions() {
    RegistryFixture fixture = registryFixture();
    Set<Long> users = new HashSet<>();
    for (int i = 0; i < 129; i++) {
      users.add((long) i);
    }
    when(fixture.registry.reconcileSnapshot()).thenReturn(new ReconcileSnapshot(List.of(), users));
    var grants = accountGrants(fixture);

    grants.reconcileGrants();

    var batches = ArgumentCaptor.<List<Long>>captor();
    verify(fixture.accounts, times(2)).grantEligibility(batches.capture(), eq(Set.of()));
    assertEquals(List.of(128, 1), batches.getAllValues().stream().map(List::size).toList());
    Set<Long> checked = new HashSet<>();
    batches.getAllValues().forEach(checked::addAll);
    assertEquals(users, checked);
  }

  @Test
  void delayedDisableHintAfterRecoveryRevokesOnlyTheOriginalLogin() throws Exception {
    RegistryFixture fixture = registryFixture();
    var oldLogin = new DaemonGrantRegistry.Owner(ACTOR, UUID.randomUUID(), UUID.randomUUID());
    var newLogin = new DaemonGrantRegistry.Owner(ACTOR, UUID.randomUUID(), UUID.randomUUID());
    var oldGrant = entry(oldLogin, OPERATION, "ide-data", ByteString.EMPTY);
    var newGrant = entry(newLogin, nextId(), "ide-data", ByteString.EMPTY);
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(new ReconcileSnapshot(List.of(oldGrant, newGrant), Set.of(ACTOR)));
    when(fixture.accounts.grantEligibility(List.of(ACTOR), Set.of(ACTOR)))
        .thenReturn(Map.of(ACTOR, new GrantEligibility(true, Set.of(newLogin.loginSessionId()))));
    var revoke = new CompletableFuture<Predicate<DaemonGrantRegistry.Entry>>();
    when(fixture.registry.revoke(
            eq(oldGrant.environmentId()), eq(oldGrant.daemonInstanceId()), any()))
        .thenAnswer(
            call -> {
              revoke.complete(call.getArgument(2));
              return CompletableFuture.completedFuture(null);
            });
    accountGrants(fixture);

    hint(fixture, "studio_account_disabled").accept(ACTOR.toString());

    var revoked = revoke.get(2, TimeUnit.SECONDS);
    assertTrue(revoked.test(oldGrant));
    assertFalse(revoked.test(newGrant));
    verify(fixture.registry).enableUser(ACTOR);
    verify(fixture.registry, never()).disableUser(ACTOR);
    verify(fixture.accounts).grantEligibility(List.of(ACTOR), Set.of(ACTOR));
    verify(fixture.registry).reconcileSnapshot();
    verify(fixture.registry, never()).entries();
    verify(fixture.registry).setHoldersPresent(Map.of(oldLogin, false));
  }

  @Test
  void accountHintSupersedesAnInFlightAccountRead() throws Exception {
    RegistryFixture fixture = registryFixture();
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(new ReconcileSnapshot(List.of(), Set.of(ACTOR)));
    var readStarted = new CountDownLatch(1);
    var releaseRead = new CountDownLatch(1);
    when(fixture.accounts.grantEligibility(List.of(ACTOR), Set.of()))
        .thenAnswer(
            call -> {
              readStarted.countDown();
              assertTrue(releaseRead.await(2, TimeUnit.SECONDS));
              return Map.of(ACTOR, new GrantEligibility(true, Set.of()));
            })
        .thenReturn(Map.of(ACTOR, new GrantEligibility(false, Set.of())));
    var fenced = new CountDownLatch(1);
    doAnswer(
            call -> {
              fenced.countDown();
              return null;
            })
        .when(fixture.registry)
        .disableUser(ACTOR);
    accountGrants(fixture);

    hint(fixture, "chat_space_access").accept("access changed");
    try {
      assertTrue(readStarted.await(2, TimeUnit.SECONDS));
      hint(fixture, "studio_account_disabled").accept(ACTOR.toString());
    } finally {
      releaseRead.countDown();
    }
    assertTrue(fenced.await(2, TimeUnit.SECONDS));
    verify(fixture.registry, never()).enableUser(ACTOR);
  }

  private RelayGrants accountGrants(RegistryFixture fixture) {
    return grants(
        mock(JdbcClient.class),
        ignored -> Optional.empty(),
        mock(PostgresqlEnvOperationLedger.class),
        fixture);
  }

  private static Consumer<String> hint(RegistryFixture fixture, String topic) {
    ArgumentCaptor<Consumer<String>> callback = ArgumentCaptor.captor();
    verify(fixture.notifications).subscribe(eq(topic), callback.capture(), any());
    return callback.getValue();
  }

  @Test
  void accessHintAndResyncReturnWhileReconcileIsBlockedAndQueueAnotherPass() throws Exception {
    RegistryFixture fixture = registryFixture();
    AtomicReference<Runnable> onResync = new AtomicReference<>();
    doAnswer(
            invocation -> {
              onResync.set(invocation.getArgument(2));
              return null;
            })
        .when(fixture.notifications)
        .subscribe(eq("studio_account_logout"), any(), any());
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch repeated = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    when(fixture.registry.reconcileSnapshot())
        .thenAnswer(
            ignored -> {
              if (calls.incrementAndGet() == 1) {
                started.countDown();
                release.await();
              } else {
                repeated.countDown();
              }
              return new ReconcileSnapshot(List.of(), Set.of());
            });
    grants(
        mock(JdbcClient.class),
        ignored -> Optional.empty(),
        mock(PostgresqlEnvOperationLedger.class),
        fixture);
    try (var listener = Executors.newSingleThreadExecutor()) {
      try {
        var notification = listener.submit(onResync.get());
        assertTrue(started.await(2, TimeUnit.SECONDS));
        notification.get(2, TimeUnit.SECONDS);
        listener
            .submit(() -> hint(fixture, "chat_space_access").accept("access changed"))
            .get(2, TimeUnit.SECONDS);
        assertEquals(1, calls.get());
      } finally {
        release.countDown();
      }
      assertTrue(repeated.await(2, TimeUnit.SECONDS));
    }
  }

  @ParameterizedTest
  @MethodSource("studioFileGrants")
  void executionSweepLeavesStudioTransfersAlone(FileStreamGrant file) {
    RegistryFixture fixture = registryFixture();
    var owner = new DaemonGrantRegistry.Owner(ACTOR, null, UUID.randomUUID());
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(
            new ReconcileSnapshot(
                List.of(entry(owner, OPERATION, "file", file.toByteString())), Set.of(ACTOR)));
    ExecutionLookup lookup = mock(ExecutionLookup.class);
    RelayGrants grants =
        grants(mock(JdbcClient.class), lookup, mock(PostgresqlEnvOperationLedger.class), fixture);

    grants.reconcileGrants();

    verifyNoInteractions(lookup);
    verify(fixture.registry, never()).setHoldersPresent(argThat(decisions -> !decisions.isEmpty()));
    verify(fixture.registry, never()).endExecutionOwner(any(), any(), any());
  }

  private static List<FileStreamGrant> studioFileGrants() {
    return List.of(
        FileStreamGrant.newBuilder()
            .setUpload(
                FileUploadGrant.newBuilder().setCwd("/work").setOperationKey(OPERATION.toString()))
            .build(),
        FileStreamGrant.newBuilder()
            .setRead(FileReadGrant.newBuilder().setManagedEntryId(GENERATION.toString()))
            .build());
  }

  @ParameterizedTest
  @MethodSource("executionEntries")
  void targetOwnerRenewsActiveExecutionAndRevokesEndedExecution(DaemonGrantRegistry.Entry entry) {
    RegistryFixture fixture = registryFixture();
    Long malformedId = nextId();
    var malformed =
        entry(
            new DaemonGrantRegistry.Owner(ACTOR, null, GENERATION),
            malformedId,
            "file",
            ByteString.copyFrom(new byte[] {0}));
    when(fixture.registry.reconcileSnapshot())
        .thenReturn(new ReconcileSnapshot(List.of(malformed, entry), Set.of(ACTOR)));
    ExecutionLookup lookup = mock(ExecutionLookup.class);
    when(lookup.find(EXECUTION)).thenReturn(Optional.of(execution())).thenReturn(Optional.empty());
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(
            Optional.of(
                registered(
                    "exec".equals(entry.grant().getKey().getStreamType())
                        ? EnvOperationKey.Kind.EXEC
                        : EnvOperationKey.Kind.COPY)));
    RelayGrants grants = grants(mock(JdbcClient.class), lookup, ledger, fixture);

    grants.reconcileGrants();
    verify(fixture.registry).setHoldersPresent(Map.of(entry.owner(), true));
    verify(fixture.registry, never()).endExecutionOwner(any(), any(), any());

    grants.reconcileGrants();
    verify(lookup, never()).find(malformedId);
    verify(fixture.registry).setHoldersPresent(Map.of(entry.owner(), false));
    verify(fixture.registry)
        .endExecutionOwner(entry.environmentId(), entry.daemonInstanceId(), entry.owner());
  }

  private static List<DaemonGrantRegistry.Entry> executionEntries() {
    var owner = new DaemonGrantRegistry.Owner(ACTOR, null, RelayGrants.executionHolder(EXECUTION));
    var exec =
        ExecStreamGrant.newBuilder()
            .setExecutionId(EXECUTION)
            .setControlId(TURN)
            .setWorkdir("/work")
            .build();
    var copy =
        FileCopyGrant.newBuilder()
            .setExecutionId(EXECUTION)
            .setControlId(TURN)
            .setReadPath("/from/file");
    return List.of(
        entry(owner, OPERATION, "exec", exec.toByteString()),
        entry(
            owner,
            OPERATION,
            "file",
            FileStreamGrant.newBuilder().setCopy(copy).build().toByteString()));
  }

  private static DaemonGrantRegistry.Entry entry(
      DaemonGrantRegistry.Owner owner, Long operationId, String type, ByteString params) {
    GrantKey key =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(new byte[32]))
            .setStreamType(type)
            .setReference(operationId.toString())
            .build();
    Grant grant = Grant.newBuilder().setKey(key).setParams(params).build();
    return new DaemonGrantRegistry.Entry(
        EnvironmentId.of(TARGET_ENV), INSTANCE.toString(), owner, grant);
  }

  @Test
  void relayOnlySourceSuppressesP2pForNonOwner() {
    RelayGrants.Target target = issueWithRelayOnly(true, false, nextId());

    assertNotNull(target);
    assertNull(target.p2p());
  }

  @Test
  void relayOnlySourceOwnerMayUseP2p() {
    RelayGrants.Target target = issueWithRelayOnly(true, false, ACTOR, nextId());

    assertNotNull(target);
    assertNotNull(target.p2p());
  }

  @Test
  void relayOnlyTargetSuppressesP2pForNonOwnerButNotItsOwner() {
    RelayGrants.Target denied = issueWithRelayOnly(false, true, nextId());
    RelayGrants.Target owner = issueWithRelayOnly(false, true, ACTOR);

    assertNotNull(denied);
    assertNull(denied.p2p());
    assertNotNull(owner);
    assertNotNull(owner.p2p());
  }

  @Test
  void inactiveExecutionDoesNotIssueGrant() {
    RegistryFixture fixture = registryFixture();
    RelayGrants grants =
        grants(
            mock(JdbcClient.class),
            ignored -> Optional.empty(),
            mock(PostgresqlEnvOperationLedger.class),
            fixture);

    assertNull(grants.issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work"));
  }

  @Test
  void reconcileGrantsIsolatesRuntimeExceptionSoScheduledTicksContinue() throws Exception {
    RegistryFixture fixture = registryFixture();
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch secondTickCompleted = new CountDownLatch(1);
    when(fixture.registry.reconcileSnapshot())
        .thenAnswer(
            ignored -> {
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("transient snapshot failure");
              }
              secondTickCompleted.countDown();
              return new ReconcileSnapshot(List.of(), Set.of());
            });
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    RelayGrants grants =
        new RelayGrants(
            mock(JdbcClient.class),
            ignored -> Optional.empty(),
            mock(PostgresqlEnvOperationLedger.class),
            fixture.provider,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            nodes,
            mock(NodeRpc.class),
            fixture.environmentRegistry,
            environments,
            fixture.notifications,
            new BrowserGrants(fixture.accounts, fixture.provider),
            fixture.accounts,
            scheduler,
            Duration.ofMillis(10));
    grantsToClose.add(grants);
    try {
      assertTrue(
          secondTickCompleted.await(2, TimeUnit.SECONDS),
          "periodic reconcileGrants stopped after a single RuntimeException");
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void reconcileGrantsDoesNotSwallowJvmError() {
    RegistryFixture fixture = registryFixture();
    when(fixture.registry.reconcileSnapshot()).thenThrow(new AssertionError("fatal jvm error"));
    RelayGrants grants = accountGrants(fixture);

    assertThrows(AssertionError.class, grants::reconcileGrants);
  }

  private RelayGrants.Target issueWithRelayOnly(
      boolean sourceRelayOnly, boolean targetRelayOnly, Long targetOwner) {
    return issueWithRelayOnly(sourceRelayOnly, targetRelayOnly, nextId(), targetOwner);
  }

  private RelayGrants.Target issueWithRelayOnly(
      boolean sourceRelayOnly, boolean targetRelayOnly, Long sourceOwner, Long targetOwner) {
    RegistryFixture fixture = registryFixture();
    Execution execution = execution();
    ExecutionLookup lookup = ignored -> Optional.of(execution);
    PostgresqlEnvOperationLedger ledger = mock(PostgresqlEnvOperationLedger.class);
    when(ledger.authorized(OPERATION))
        .thenReturn(Optional.of(registered(EnvOperationKey.Kind.EXEC)));
    return grants(
            jdbcFor(daemon(SOURCE_ENV, GENERATION), daemon(TARGET_ENV, GENERATION)),
            lookup,
            ledger,
            fixture,
            environment(SOURCE_ENV, sourceOwner, sourceRelayOnly),
            environment(TARGET_ENV, targetOwner, targetRelayOnly))
        .issueExec(EXECUTION, TARGET_ENV, OPERATION, "/work");
  }

  private RelayGrants grants(
      JdbcClient jdbc,
      ExecutionLookup lookup,
      PostgresqlEnvOperationLedger ledger,
      RegistryFixture fixture) {
    return grants(
        jdbc,
        lookup,
        ledger,
        fixture,
        environment(SOURCE_ENV, ACTOR, false),
        environment(TARGET_ENV, nextId(), false));
  }

  private RelayGrants grants(
      JdbcClient jdbc,
      ExecutionLookup lookup,
      PostgresqlEnvOperationLedger ledger,
      RegistryFixture fixture,
      Environment sourceEnvironment,
      Environment targetEnvironment) {
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(any()))
        .thenAnswer(ignored -> Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    when(environments.getById(SOURCE_ENV)).thenReturn(sourceEnvironment);
    when(environments.getById(TARGET_ENV)).thenReturn(targetEnvironment);
    RelayGrants grants =
        new RelayGrants(
            jdbc,
            lookup,
            ledger,
            fixture.provider,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            nodes,
            mock(NodeRpc.class),
            fixture.environmentRegistry,
            environments,
            fixture.notifications,
            new BrowserGrants(fixture.accounts, fixture.provider),
            fixture.accounts);
    grantsToClose.add(grants);
    return grants;
  }

  private static Environment environment(Long id, Long owner, boolean relayOnly) {
    Environment environment = new Environment();
    environment.setId(id);
    environment.setOwnerUserId(owner);
    environment.setRelayOnly(relayOnly);
    return environment;
  }

  private static RegistryFixture registryFixture() {
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.reconcileSnapshot()).thenReturn(new ReconcileSnapshot(List.of(), Set.of()));
    when(provider.getObject()).thenReturn(server);
    EnvironmentRegistry environmentRegistry = mock(EnvironmentRegistry.class);
    when(environmentRegistry.supportsReadyCapability(any(), any(), any())).thenReturn(true);
    RegistryFixture fixture =
        new RegistryFixture(provider, registry, environmentRegistry, mock(NotificationBus.class));
    when(fixture.accounts.grantEligibility(List.of(ACTOR), Set.of()))
        .thenReturn(Map.of(ACTOR, new GrantEligibility(true, Set.of())));
    when(registry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              fixture.grant = invocation.getArgument(3);
              return CompletableFuture.completedFuture(null);
            });
    when(registry.revoke(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
    when(registry.endExecutionOwner(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    return fixture;
  }

  private static PostgresqlEnvOperationLedger.Operation registered(EnvOperationKey.Kind kind) {
    EnvOperationKey key =
        EnvOperationKey.newBuilder()
            .setKind(kind)
            .setOperationId(OPERATION)
            .setSourceExecutionId(EXECUTION)
            .setControlId(TURN)
            .build();
    return new PostgresqlEnvOperationLedger.Operation(
        key,
        SOURCE_ENV,
        kind == EnvOperationKey.Kind.COPY ? SOURCE_ENV : null,
        TARGET_ENV,
        INSTANCE,
        null,
        null,
        "0".repeat(64));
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
        TURN, ACTOR, nextId(), nextId(), nextId(), SPACE, SOURCE_ENV, "/work", null);
  }

  private static Daemon daemon(Long environment, UUID generation) {
    return new Daemon(environment, INSTANCE, generation, KEY);
  }

  private static UUID id(String value) {
    return UUID.fromString(value);
  }

  private static final class RegistryFixture {
    private final ObjectProvider<EnvironmentDaemonServer> provider;
    private final DaemonGrantRegistry registry;
    private final EnvironmentRegistry environmentRegistry;
    private final NotificationBus notifications;
    private final StudioAccountService accounts = mock(StudioAccountService.class);
    private Grant grant;

    private RegistryFixture(
        ObjectProvider<EnvironmentDaemonServer> provider,
        DaemonGrantRegistry registry,
        EnvironmentRegistry environmentRegistry,
        NotificationBus notifications) {
      this.provider = provider;
      this.registry = registry;
      this.environmentRegistry = environmentRegistry;
      this.notifications = notifications;
    }
  }
}
