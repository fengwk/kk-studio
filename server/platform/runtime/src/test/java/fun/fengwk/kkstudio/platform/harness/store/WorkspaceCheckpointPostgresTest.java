package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.work.WorkNotifications;

import javax.sql.DataSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class WorkspaceCheckpointPostgresTest {
  private static final Long ENV_ID = TestIds.id(38430716829176081L);
  private static final UUID DAEMON_ID = TestIds.key(902);
  private static final Long OWNER_ID = TestIds.id(384307168157543082L);
  private static final UUID NODE_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

  private DataSource dataSource;
  private JdbcTemplate jdbc;
  private HarnessStore store;
  private WorkspaceCheckpointRecorder recorder;
  private EnvironmentHostRoutes hostRoutes;
  private HostWorkspace host;
  private ThreadWorkspaces workspaces;
  private ObjectProvider<ThreadWorkspaces> workspacesProvider;
  private ObjectProvider<HostWorkspace> hostProvider;
  private final AtomicReference<Optional<HostStamp>> currentRoute = new AtomicReference<>();

  @BeforeEach
  void setUp() {
    PostgresqlHarnessStoreFixture.reset();
    PostgresqlHarnessStoreFixture.seedEnvironment(ENV_ID);
    dataSource = PostgresqlHarnessStoreFixture.dataSource();
    jdbc = new JdbcTemplate(dataSource);
    DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
    jdbc.update(
        "insert into cluster_node (id, internal_url, lease_until) values (?, 'https://node.local', now() + interval '1 hour') on conflict do nothing",
        NODE_ID);
    jdbc.update(
        """
        insert into environment_connection (
            environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, last_seen_at, lease_until
        ) values (?, ?, ?, ?, ?, ?, 'READY', now(), now() + interval '1 hour')
        """,
        ENV_ID,
        NODE_ID,
        UUID.randomUUID(),
        DAEMON_ID,
        UUID.randomUUID(),
        new byte[32]);

    hostRoutes = mock(EnvironmentHostRoutes.class);
    host = mock(HostWorkspace.class);
    workspaces = mock(ThreadWorkspaces.class);
    workspacesProvider = providerOf(workspaces);
    hostProvider = providerOf(host);
    currentRoute.set(Optional.of(new HostStamp(EnvironmentId.of(ENV_ID), DAEMON_ID)));
    when(hostRoutes.ready(any())).thenAnswer(invocation -> currentRoute.get());
    when(host.available(any())).thenReturn(true);
    when(host.snapshot(any(), any())).thenReturn(COMMIT);

    recorder = new WorkspaceCheckpointRecorder(hostRoutes, workspacesProvider);
    store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            transactions,
            PostgresqlHarnessStoreFixture.idGenerator(),
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(WorkspaceCheckpoints.storageFactory()),
            recorder);
  }

  @Test
  void capturesTurnEndWithEndEntryIdOutsideLocksAndWakesThread() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = closeTurn(seed, TurnEndOutcome.COMPLETED);
    AtomicReference<Boolean> transactionActive = new AtomicReference<>();
    when(host.snapshot(any(), any()))
        .thenAnswer(
            invocation -> {
              transactionActive.set(TransactionSynchronizationManager.isActualTransactionActive());
              assertEquals(
                  WorkspaceCheckpointProcessor.snapshotRequestKey(endId),
                  invocation.getArgument(1));
              // Separate physical connection locks the row NOWAIT only if the worker holds no DB
              // lock.
              List<Long> locked =
                  jdbc.query(
                      "select turn_end_entry_id from workspace_checkpoint where turn_end_entry_id = ? for update nowait",
                      (rs, row) -> rs.getObject(1, Long.class),
                      endId);
              assertEquals(List.of(endId), locked);
              return COMMIT;
            });
    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
    assertTrue(versions.findCommit(seed.sessionId, endId).isEmpty());
    assertTrue(versions.findMissingReason(seed.sessionId, endId).isEmpty());
    assertTrue(versions.isPending(seed.threadId));
    assertFalse(versions.isPending(nextFixtureId()));
    assertEquals(
        Optional.of(new WorkspaceVersions.Snapshot(null, null)),
        versions.findSnapshot(seed.sessionId, endId));
    assertTrue(versions.findSnapshot(seed.sessionId, endId).orElseThrow().pending());
    assertEquals(1, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));

    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId);
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, seed.threadId));
          return null;
        });
    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claimCheckpoint(endId));

    assertTrue(!Boolean.TRUE.equals(transactionActive.get()));
    assertEquals(Optional.of(COMMIT), versions.findCommit(seed.sessionId, endId));
    assertFalse(versions.isPending(seed.threadId));
    assertEquals(
        Optional.of(new WorkspaceVersions.Snapshot(COMMIT, null)),
        versions.findSnapshot(seed.sessionId, endId));
    assertTrue(versions.findMissingReason(seed.sessionId, endId).isEmpty());
    assertTrue(versions.findCommit(nextFixtureId(), endId).isEmpty());
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));
    verify(host, times(1))
        .snapshot(
            eq(
                new HostWorkspace.Target(
                    new HostStamp(EnvironmentId.of(ENV_ID), DAEMON_ID),
                    seed.sessionId,
                    seed.threadId)),
            eq(WorkspaceCheckpointProcessor.snapshotRequestKey(endId)));
    boolean threadWoken =
        store.transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, seed.threadId)).isPresent());
    assertTrue(threadWoken, "capture completion wakes THREAD");
  }

  @Test
  void deletedCheckpointReleasesClaimWithoutCallingHost() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = closeTurn(seed, TurnEndOutcome.COMPLETED);
    var claim = claimCheckpoint(endId);
    assertEquals(
        1, jdbc.update("delete from workspace_checkpoint where turn_end_entry_id = ?", endId));
    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claim);
    verify(host, never()).snapshot(any(), any());
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));
  }

  @Test
  void turnEndAndCheckpointRegistrationRollBackTogether() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = nextFixtureId();
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(seed.threadId);
                  Long assistant = nextFixtureId();
                  tx.entries()
                      .insert(
                          new Entry(
                              assistant,
                              seed.sessionId,
                              seed.turnParentId,
                              StoreTestSupport.assistantPayload(),
                              tx.now()));
                  tx.entries()
                      .insert(
                          new Entry(
                              endId,
                              seed.sessionId,
                              assistant,
                              new TurnEndPayload(
                                  seed.startId, TurnEndOutcome.COMPLETED, false, null),
                              tx.now()));
                  throw new IllegalStateException("abort turn close");
                }));
    assertEquals(0, countRows(endId));
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));
  }

  /** 模型回合与原生进程启动都会改动工作区，上一回合的采集完成前两者都不得提交。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void threadFenceBlocksNewExecutionUntilCaptureCompletes(boolean nativeLaunch) {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    closeTurn(seed, TurnEndOutcome.COMPLETED);
    Long nextStart = nextFixtureId();

    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId);
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, seed.threadId));
          return null;
        });
    ClaimedWork threadClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();

    AtomicInteger delegateCalls = new AtomicInteger();
    var guarded =
        new WorkspaceCheckpointThreadFence(providerOf(store))
            .wrap(
                claim ->
                    store.transaction(
                        tx -> {
                          delegateCalls.getAndIncrement();
                          tx.threads().lock(seed.threadId);
                          tx.entries()
                              .insert(
                                  new Entry(
                                      nextStart,
                                      seed.sessionId,
                                      seed.lastEndId,
                                      nativeLaunch
                                          ? new NativeLaunchPayload(
                                              seed.identity,
                                              new BranchSettings(seed.agentId, null),
                                              seed.threadId,
                                              List.of())
                                          : new TurnStartPayload(
                                              TurnStartReason.CONTINUATION,
                                              new BranchSettings(seed.agentId, null),
                                              seed.threadId,
                                              seed.identity),
                                      tx.now()));
                          return null;
                        }));
    guarded.accept(threadClaim);

    assertEquals(1, delegateCalls.get());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from harness_entry where id = ?", Integer.class, nextStart));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ? and lease_token is null",
            Integer.class,
            seed.threadId));

    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claimCheckpoint(seed.lastEndId));

    ClaimedWork nextClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    guarded.accept(nextClaim);
    assertEquals(2, delegateCalls.get());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_entry where id = ?", Integer.class, nextStart));
  }

  @Test
  void localControlNormalizationExistingOfflineConcurrentAndMissingPlacementAreExplicit() {
    ThreadSeed local = seedPublicThread("local", TurnStartReason.INPUT);
    when(workspaces.find(local.threadId))
        .thenReturn(
            Optional.of(new Directory(local.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    assertMissingOnly(
        closeTurn(local, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_LOCAL_BOUNDARY);

    Long stop = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(local.threadId);
          tx.entries()
              .insert(
                  new Entry(
                      stop,
                      local.sessionId,
                      local.lastEndId,
                      new StopPayload(TurnEndReason.USER_STOP, local.threadId),
                      tx.now()));
          return null;
        });
    assertEquals(0, countRows(stop));
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), stop));

    // HISTORY_CUT + new INPUT TURN_START in one normalization transaction must commit without loop.
    ThreadSeed cut = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(cut.threadId))
        .thenReturn(Optional.of(new Directory(cut.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long cutEnd = nextFixtureId();
    Long cutStart2 = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(cut.threadId);
          tx.entries()
              .insert(
                  new Entry(
                      cutEnd,
                      cut.sessionId,
                      cut.startId,
                      new TurnEndPayload(
                          cut.startId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      cutStart2,
                      cut.sessionId,
                      cutEnd,
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          new BranchSettings(cut.agentId, null),
                          cut.threadId,
                          cut.identity),
                      tx.now()));
          return null;
        });
    assertMissingOnly(cutEnd, WorkspaceVersions.REASON_NORMALIZATION_CUT);
    assertEquals(1, countRowsByThread(cut.threadId));

    ThreadSeed existing = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(existing.threadId))
        .thenReturn(
            Optional.of(new Directory(existing.sessionId, ENV_ID, WorkspaceMode.EXISTING, "/x")));
    assertMissingOnly(
        closeTurn(existing, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_EXISTING_WORKSPACE);

    currentRoute.set(Optional.empty());
    ThreadSeed offline = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(offline.threadId))
        .thenReturn(
            Optional.of(new Directory(offline.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    assertMissingOnly(
        closeTurn(offline, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_HOST_DISCONNECTED);

    currentRoute.set(Optional.of(new HostStamp(EnvironmentId.of(ENV_ID), DAEMON_ID)));
    ThreadSeed shell = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(shell.threadId))
        .thenReturn(
            Optional.of(new Directory(shell.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    jdbc.update(
        """
        insert into harness_shell_job (
            id, thread_id, turn_start_entry_id, environment_id, title, request, status, deadline_at
        ) values (?, ?, ?, ?, 'bg', '{}'::jsonb, 'READY', now() + interval '1 minute')
        """,
        nextFixtureId(),
        shell.threadId,
        shell.startId,
        ENV_ID);
    assertMissingOnly(
        closeTurn(shell, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_CONCURRENT_WRITE);

    // Without ThreadWorkspaces / ChatSpace bean: explicit reason row, never silent fallback.
    when(workspacesProvider.getIfAvailable()).thenReturn(null);
    ThreadSeed noBean = seedPublicThread("builtin", TurnStartReason.INPUT);
    assertMissingOnly(
        closeTurn(noBean, TurnEndOutcome.COMPLETED),
        WorkspaceVersions.REASON_PLACEMENT_UNAVAILABLE);

    verify(host, never()).snapshot(any(), any());
  }

  @Test
  void unplacedSessionsAndInternalSubagentTurnsHaveNoPublicCheckpoint() {
    when(workspaces.find(any())).thenReturn(Optional.empty());
    ThreadSeed unplaced = seedPublicThread("builtin", TurnStartReason.INPUT);
    assertEquals(0, countRows(closeTurn(unplaced, TurnEndOutcome.COMPLETED)));

    ThreadSeed root = seedPublicThread("builtin", TurnStartReason.INPUT);
    Long subThread = nextFixtureId();
    Long subStart = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(root.threadId);
          Long head = tx.threads().find(root.threadId).orElseThrow().headEntryId();
          jdbc.update(
              "insert into harness_thread (id, session_id, parent_thread_id, head_entry_id, name, root_thread_id, kind, execution_control, input_through_sequence, next_command_sequence, version) values (?, ?, ?, ?, 'sub', ?, 'SUBAGENT', 'RUNNABLE', 0, 1, 0)",
              subThread,
              root.sessionId,
              root.threadId,
              head,
              root.threadId);
          return null;
        });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(subThread);
                  tx.entries()
                      .insert(
                          new Entry(
                              subStart,
                              root.sessionId,
                              tx.threads().find(subThread).orElseThrow().headEntryId(),
                              new TurnStartPayload(
                                  TurnStartReason.INPUT,
                                  new BranchSettings(root.agentId, null),
                                  subThread,
                                  root.identity),
                              tx.now()));
                  return null;
                }),
        "A regular subagent cannot borrow its parent's control identity");
    store.transaction(
        tx -> {
          tx.threads().lock(subThread);
          Long head = tx.threads().find(subThread).orElseThrow().headEntryId();
          Long childAgent = nextFixtureId();
          var childIdentity =
              new TurnIdentity(
                  nextFixtureId(),
                  OWNER_ID,
                  root.identity.spaceId(),
                  new TurnIdentity.AgentRef(childAgent, OWNER_ID, "builtin"),
                  root.identity.placement(),
                  List.of(root.agentId),
                  root.identity.authorizationEpoch());
          tx.entries()
              .insert(
                  new Entry(
                      subStart,
                      root.sessionId,
                      head,
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          new BranchSettings(childAgent, null),
                          subThread,
                          childIdentity),
                      tx.now()));
          return null;
        });
    Long subEnd = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(subThread);
          tx.entries()
              .insert(
                  new Entry(
                      subEnd,
                      root.sessionId,
                      subStart,
                      new TurnEndPayload(
                          subStart, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
                      tx.now()));
          return null;
        });
    assertEquals(0, countRows(subEnd));
  }

  @Test
  void staleRouteAndDisconnectBeforeCaptureNeverCallSnapshot() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = closeTurn(seed, TurnEndOutcome.COMPLETED);
    currentRoute.set(Optional.of(new HostStamp(EnvironmentId.of(ENV_ID), UUID.randomUUID())));

    WorkspaceCheckpointProcessor processor =
        new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider);
    processor.process(claimCheckpoint(endId));

    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
    assertEquals(
        Optional.of(WorkspaceVersions.REASON_HOST_ROUTE_STALE),
        versions.findMissingReason(seed.sessionId, endId));
    verify(host, never()).snapshot(any(), any());
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));

    currentRoute.set(Optional.of(new HostStamp(EnvironmentId.of(ENV_ID), DAEMON_ID)));
    ThreadSeed second = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(second.threadId))
        .thenReturn(
            Optional.of(new Directory(second.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long secondEnd = closeTurn(second, TurnEndOutcome.COMPLETED);
    currentRoute.set(Optional.empty());
    processor.process(claimCheckpoint(secondEnd));
    assertEquals(
        Optional.of(WorkspaceVersions.REASON_HOST_DISCONNECTED),
        versions.findMissingReason(second.sessionId, secondEnd));
    verify(host, never()).snapshot(any(), any());
  }

  @Test
  void lostLeaseLeavesRowPendingForIdempotentRedeliveryAndFailureIsExplicit() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = closeTurn(seed, TurnEndOutcome.COMPLETED);
    String recoveredCommit = "fedcba9876543210fedcba9876543210fedcba98";
    AtomicBoolean dropFirstLease = new AtomicBoolean(true);
    when(host.snapshot(any(), any()))
        .thenAnswer(
            invocation -> {
              if (dropFirstLease.getAndSet(false)) {
                jdbc.update(
                    "update durable_work set lease_token = ? where target_kind = ? and target_id = ?",
                    UUID.randomUUID(),
                    WorkspaceCheckpoints.WORK_TYPE.value(),
                    endId);
              }
              return recoveredCommit;
            });
    WorkspaceCheckpointProcessor processor =
        new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider);
    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));

    processor.process(claimCheckpoint(endId));
    assertTrue(versions.findCommit(seed.sessionId, endId).isEmpty(), "lost owner cannot settle");

    jdbc.update(
        "update durable_work set lease_token = null, lease_until = null where target_kind = ? and target_id = ?",
        WorkspaceCheckpoints.WORK_TYPE.value(),
        endId);
    processor.process(claimCheckpoint(endId));
    assertEquals(Optional.of(recoveredCommit), versions.findCommit(seed.sessionId, endId));
    verify(host, times(2))
        .snapshot(any(), eq(WorkspaceCheckpointProcessor.snapshotRequestKey(endId)));

    ThreadSeed failed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(failed.threadId))
        .thenReturn(
            Optional.of(new Directory(failed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long failedEnd = closeTurn(failed, TurnEndOutcome.COMPLETED);
    when(host.snapshot(any(), any())).thenThrow(new IllegalStateException("git failed"));
    processor.process(claimCheckpoint(failedEnd));
    assertEquals(
        Optional.of(WorkspaceVersions.REASON_SNAPSHOT_FAILED),
        versions.findMissingReason(failed.sessionId, failedEnd));
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), failedEnd));
  }

  @Test
  void priorPendingBoundaryIsNeverOverwrittenAndUsesExistingTransientRetry() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long firstEnd = closeTurn(seed, TurnEndOutcome.COMPLETED);
    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
    assertTrue(versions.isPending(seed.threadId));

    Long collidingEnd = nextFixtureId();
    assertThrows(
        TurnResolveTransientException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(seed.threadId);
                  recorder.afterEntryInserted(
                      (PostgresqlHarnessTransaction) tx,
                      new Entry(
                          collidingEnd,
                          seed.sessionId,
                          seed.lastEndId,
                          new TurnEndPayload(seed.startId, TurnEndOutcome.COMPLETED, false, null),
                          tx.now()));
                  return null;
                }));

    assertTrue(versions.isPending(seed.threadId));
    assertEquals(
        Optional.of(new WorkspaceVersions.Snapshot(null, null)),
        versions.findSnapshot(seed.sessionId, firstEnd));
    assertEquals(0, countRows(collidingEnd));
    assertEquals(1, countRowsByThread(seed.threadId));
    assertEquals(1, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), firstEnd));

    // Once the earlier capture settles, the retried closure can proceed without stale host writes.
    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claimCheckpoint(firstEnd));
    assertFalse(versions.isPending(seed.threadId));
    assertEquals(Optional.of(COMMIT), versions.findCommit(seed.sessionId, firstEnd));
    verify(host, times(1))
        .snapshot(any(), eq(WorkspaceCheckpointProcessor.snapshotRequestKey(firstEnd)));
  }

  @Test
  void unfinishedChildTasksUnconfirmedExitsAndParallelToolsAreImmediateUnavailable() {
    ThreadSeed childRoot = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(childRoot.threadId))
        .thenReturn(
            Optional.of(new Directory(childRoot.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long childId = nextFixtureId();
    jdbc.update(
        "insert into harness_thread (id, session_id, parent_thread_id, head_entry_id, name, root_thread_id, kind, execution_control, input_through_sequence, next_command_sequence, version) values (?, ?, ?, ?, 'child', ?, 'SUBAGENT', 'RUNNABLE', 0, 1, 0)",
        childId,
        childRoot.sessionId,
        childRoot.threadId,
        childRoot.turnParentId,
        childRoot.threadId);
    jdbc.update(
        "insert into durable_work (target_kind, target_id, available_at, wake_version) values ('THREAD', ?, current_timestamp, 1)",
        childId);
    assertMissingOnly(
        closeTurn(childRoot, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_CONCURRENT_WRITE);

    ThreadSeed exitSeed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(exitSeed.threadId))
        .thenReturn(
            Optional.of(new Directory(exitSeed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    jdbc.update(
        "insert into harness_execution_exit (execution_id, thread_id, turn_start_entry_id, invocation_id, attempt, owner_lease_token, kind, status) values (?, ?, ?, ?, 1, ?, 'TOOL', 'UNCONFIRMED')",
        nextFixtureId(),
        exitSeed.threadId,
        exitSeed.startId,
        nextFixtureId(),
        UUID.randomUUID());
    assertMissingOnly(
        closeTurn(exitSeed, TurnEndOutcome.COMPLETED), WorkspaceVersions.REASON_CONCURRENT_WRITE);

    ThreadSeed parallelTool = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(parallelTool.threadId))
        .thenReturn(
            Optional.of(
                new Directory(parallelTool.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long closeAssist = parallelTool.turnParentId;
    jdbc.update(
        "insert into harness_tool_invocation (id, thread_id, turn_start_entry_id, assistant_entry_id, call_index, call, status, attempt) values (?, ?, ?, ?, 0, '{}'::jsonb, 'RUNNING', 1)",
        nextFixtureId(),
        parallelTool.threadId,
        parallelTool.startId,
        closeAssist);
    assertMissingOnly(
        closeTurn(parallelTool, TurnEndOutcome.COMPLETED),
        WorkspaceVersions.REASON_CONCURRENT_WRITE);
    verify(host, never()).snapshot(any(), any());
  }

  @Test
  void schemaConstrainsCommitHexAndPendingHostAndSupportsSha256Commits() {
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    // Pending row with missing environment or daemon stamp violates ck_workspace_checkpoint_result.
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "insert into workspace_checkpoint (session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id, commit_id, unavailable_reason) values (?, ?, ?, null, ?, null, null)",
                seed.sessionId,
                seed.startId,
                seed.threadId,
                DAEMON_ID));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "insert into workspace_checkpoint (session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id, commit_id, unavailable_reason) values (?, ?, ?, ?, null, null, null)",
                seed.sessionId,
                seed.startId,
                seed.threadId,
                ENV_ID));

    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long badEnd = closeTurn(seed, TurnEndOutcome.COMPLETED);
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "update workspace_checkpoint set commit_id = 'ABC123' where turn_end_entry_id = ?",
                badEnd));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "update workspace_checkpoint set commit_id = ? where turn_end_entry_id = ?",
                "A".repeat(40),
                badEnd));

    String sha256 = "b".repeat(64);
    when(host.snapshot(any(), any())).thenReturn(sha256);
    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claimCheckpoint(badEnd));
    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
    assertEquals(Optional.of(sha256), versions.findCommit(seed.sessionId, badEnd));
    assertEquals(
        new WorkspaceVersions.Snapshot(sha256, null),
        versions.findSnapshot(seed.sessionId, badEnd).orElseThrow());

    // Non-hex host output is recorded as an explicit failure instead of poisoning the DB
    // constraint.
    ThreadSeed invalidHost = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(invalidHost.threadId))
        .thenReturn(
            Optional.of(new Directory(invalidHost.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long invalidEnd = closeTurn(invalidHost, TurnEndOutcome.COMPLETED);
    when(host.snapshot(any(), any())).thenReturn("not-a-commit");
    new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider)
        .process(claimCheckpoint(invalidEnd));
    assertEquals(
        Optional.of(WorkspaceVersions.REASON_SNAPSHOT_FAILED),
        versions.findMissingReason(invalidHost.sessionId, invalidEnd));
  }

  @Test
  void realDispatcherSettlesDisconnectedCaptureWithoutShortPolling() throws Exception {
    assertFalse(WorkspaceCheckpoints.WORK_TYPE.environmentAffinity());
    ThreadSeed seed = seedPublicThread("builtin", TurnStartReason.INPUT);
    when(workspaces.find(seed.threadId))
        .thenReturn(
            Optional.of(new Directory(seed.sessionId, ENV_ID, WorkspaceMode.MANAGED, "/m")));
    Long endId = closeTurn(seed, TurnEndOutcome.COMPLETED);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId);
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, seed.threadId));
          return null;
        });
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = ? and target_id = ? and route_key is null",
            Integer.class,
            WorkspaceCheckpoints.WORK_TYPE.value(),
            endId));

    // Environment disconnects after turn commit; even with no READY route row, non-affine work is
    // claimed.
    currentRoute.set(Optional.empty());
    jdbc.update("delete from environment_connection where environment_id = ?", ENV_ID);

    CountDownLatch threadSettled = new CountDownLatch(1);
    AtomicInteger turnStartsCommitted = new AtomicInteger();
    Long nextStartId = nextFixtureId();
    WorkspaceCheckpointProcessor processor =
        new WorkspaceCheckpointProcessor(
            providerOf(store), JdbcClient.create(dataSource), hostRoutes, hostProvider);
    WorkspaceCheckpointThreadFence fence = new WorkspaceCheckpointThreadFence(providerOf(store));
    Consumer<ClaimedWork> threadHandler =
        fence.wrap(
            claim ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(seed.threadId);
                      tx.entries()
                          .insert(
                              new Entry(
                                  nextStartId,
                                  seed.sessionId,
                                  seed.lastEndId,
                                  new TurnStartPayload(
                                      TurnStartReason.CONTINUATION,
                                      new BranchSettings(seed.agentId, null),
                                      seed.threadId,
                                      seed.identity),
                                  tx.now()));
                      if (tx.work().lockClaimed(claim).isPresent()) {
                        tx.work().complete(claim);
                      }
                      turnStartsCommitted.incrementAndGet();
                      threadSettled.countDown();
                      return null;
                    }));
    Map<WorkTargetType, Consumer<ClaimedWork>> handlers =
        Map.of(
            WorkTargetType.THREAD,
            threadHandler,
            WorkspaceCheckpoints.WORK_TYPE,
            processor::process);

    ExecutorService drain = Executors.newSingleThreadExecutor();
    ExecutorService workers = Executors.newFixedThreadPool(2);
    ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor();
    PostgresNotificationBus bus =
        new PostgresNotificationBus(
            jdbc, Set.of(), () -> Duration.ofMillis(100), () -> Duration.ofMillis(200));
    // Poll interval 30s and fence fallback 5s: finishing within 3s can only come from completion
    // wake.
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(
            Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofMillis(250), 4);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(), store, config, drain, workers, poller, handlers);
    try {
      WorkNotifications.subscribe(
          bus,
          List.of(WorkTargetType.THREAD.value(), WorkspaceCheckpoints.WORK_TYPE.value()),
          dispatcher::wake);
      bus.start();
      dispatcher.start();
      assertTrue(
          threadSettled.await(3, TimeUnit.SECONDS),
          "real dispatcher must claim non-affine WS work, settle offline reason and wake THREAD");
      verify(host, never()).snapshot(any(), any());
      WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
      assertEquals(
          Optional.of(WorkspaceVersions.REASON_HOST_DISCONNECTED),
          versions.findMissingReason(seed.sessionId, endId));
      assertFalse(versions.isPending(seed.threadId));
      assertEquals(1, turnStartsCommitted.get());
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_entry where id = ?", Integer.class, nextStartId));
      assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
              Integer.class,
              seed.threadId));
      Thread.sleep(300);
      assertEquals(1, turnStartsCommitted.get(), "no periodic re-run after settlement");
    } finally {
      dispatcher.stop();
      bus.stop();
      drain.shutdownNow();
      workers.shutdownNow();
      poller.shutdownNow();
    }
  }

  private Long closeTurn(ThreadSeed seed, TurnEndOutcome outcome) {
    Long endId = nextFixtureId();
    TurnEndReason reason = outcome == TurnEndOutcome.STOPPED ? TurnEndReason.USER_STOP : null;
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId);
          Long parent = seed.turnParentId;
          if (outcome == TurnEndOutcome.COMPLETED) {
            Long assistantId = nextFixtureId();
            seed.assistantEntryId = assistantId;
            tx.entries()
                .insert(
                    new Entry(
                        assistantId,
                        seed.sessionId,
                        parent,
                        StoreTestSupport.assistantPayload(),
                        tx.now()));
            parent = assistantId;
          }
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      seed.sessionId,
                      parent,
                      new TurnEndPayload(seed.startId, outcome, false, reason),
                      tx.now()));
          return null;
        });
    seed.lastEndId = endId;
    return endId;
  }

  private ThreadSeed seedPublicThread(String driverId, TurnStartReason startReason) {
    Long sessionId = nextFixtureId();
    Long threadId = nextFixtureId();
    Long rootEntry = nextFixtureId();
    Long startId = nextFixtureId();
    Long agentId = nextFixtureId();
    jdbc.update("insert into harness_session (id, title) values (?, 's')", sessionId);
    BranchSettings settings = new BranchSettings(agentId, null);
    store.transaction(
        tx -> {
          tx.entries()
              .insert(new Entry(rootEntry, sessionId, null, new RootPayload(settings), tx.now()));
          return null;
        });
    jdbc.update(
        "insert into harness_thread (id, session_id, head_entry_id, name, root_thread_id, request_hash, kind, execution_control, input_through_sequence, next_command_sequence, version) values (?, ?, ?, 'root', ?, ?, 'USER', 'RUNNABLE', 0, 1, 0)",
        threadId,
        sessionId,
        rootEntry,
        threadId,
        "0".repeat(64));
    TurnIdentity identity =
        new TurnIdentity(
            nextFixtureId(),
            OWNER_ID,
            nextFixtureId(),
            new TurnIdentity.AgentRef(agentId, OWNER_ID, driverId),
            new TurnIdentity.Placement(ENV_ID, OWNER_ID, "/work"),
            List.of(),
            1L);
    Long turnParent = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      sessionId,
                      rootEntry,
                      new TurnStartPayload(startReason, settings, threadId, identity),
                      tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      turnParent,
                      sessionId,
                      startId,
                      StoreTestSupport.userMessagePayload(),
                      tx.now()));
          return null;
        });
    ThreadSeed seed = new ThreadSeed(sessionId, threadId, startId, agentId, identity);
    seed.turnParentId = turnParent;
    return seed;
  }

  private ClaimedWork claimCheckpoint(Long endId) {
    return store
        .transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkspaceCheckpoints.WORK_TYPE,
                        UUID.randomUUID(),
                        Duration.ofSeconds(30),
                        null))
        .orElseThrow();
  }

  private void assertMissingOnly(Long endId, String reason) {
    WorkspaceVersions versions = new PostgresqlWorkspaceVersions(JdbcClient.create(dataSource));
    Long sessionId =
        jdbc.queryForObject(
            "select session_id from workspace_checkpoint where turn_end_entry_id = ?",
            Long.class,
            endId);
    assertTrue(versions.findCommit(sessionId, endId).isEmpty());
    assertEquals(Optional.of(reason), versions.findMissingReason(sessionId, endId));
    assertEquals(0, countWork(WorkspaceCheckpoints.WORK_TYPE.value(), endId));
  }

  private int countRows(Long endId) {
    return jdbc.queryForObject(
        "select count(*) from workspace_checkpoint where turn_end_entry_id = ?",
        Integer.class,
        endId);
  }

  private int countRowsByThread(Long threadId) {
    return jdbc.queryForObject(
        "select count(*) from workspace_checkpoint where thread_id = ?", Integer.class, threadId);
  }

  private int countWork(String kind, Long id) {
    return jdbc.queryForObject(
        "select count(*) from durable_work where target_kind = ? and target_id = ?",
        Integer.class,
        kind,
        id);
  }

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> providerOf(T value) {
    ObjectProvider<T> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(value);
    when(provider.getObject()).thenReturn(value);
    return provider;
  }

  private static final class ThreadSeed {
    final Long sessionId;
    final Long threadId;
    final Long startId;
    final Long agentId;
    final TurnIdentity identity;
    Long lastEndId;
    Long turnParentId;
    Long assistantEntryId;

    ThreadSeed(Long sessionId, Long threadId, Long startId, Long agentId, TurnIdentity identity) {
      this.sessionId = sessionId;
      this.threadId = threadId;
      this.startId = startId;
      this.agentId = agentId;
      this.identity = identity;
    }
  }
}
