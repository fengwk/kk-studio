package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlWorkspaceVersions;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Prepared;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Real PostgreSQL tests with real occupancy and checkpoint readers; only external I/O is faked. */
@Testcontainers
class ChatSpaceMergesPostgresTest {
  private static final String SOURCE_SNAPSHOT = "4".repeat(40);
  private static final String TARGET_SNAPSHOT = "5".repeat(40);
  private static final String AFTER_COMMIT = "6".repeat(40);
  private static final String NEXT_COMMIT = "7".repeat(40);

  @Container
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

  private static DriverManagerDataSource dataSource;
  private static PlatformTransactionManager transactions;
  private static JdbcClient jdbc;

  private Long actor;
  private Long agentId;
  private Long spaceId;
  private Long sessionId;
  private Long environmentId;
  private Long sourceId;
  private Long targetId;
  private Long sourceHead;
  private Long targetHead;
  private Long rootEntry;

  private final Map<Long, Directory> directories = new ConcurrentHashMap<>();
  private final Set<Long> nonConverged = ConcurrentHashMap.newKeySet();
  private final Map<Long, String> configuredSnapshots = new ConcurrentHashMap<>();
  private final Map<UUID, String> snapshotsByKey = new ConcurrentHashMap<>();
  private final List<UUID> snapshotKeys = new CopyOnWriteArrayList<>();
  private final AtomicBoolean revoked = new AtomicBoolean();
  private final AtomicReference<String> revokeCode = new AtomicReference<>();
  private final AtomicReference<Long> selectedAgent = new AtomicReference<>();
  private final AtomicReference<RuntimeException> prepareFailure = new AtomicReference<>();
  private final AtomicBoolean revokeAfterMaterials = new AtomicBoolean();
  private final AtomicBoolean loseLeaseOnSourceSnapshot = new AtomicBoolean();
  private final AtomicBoolean expireLeaseBeforeAcceptance = new AtomicBoolean();
  private final AtomicBoolean changeAgentAfterPreRead = new AtomicBoolean();
  private final AtomicBoolean exerciseNativeLocksInAcceptance = new AtomicBoolean();
  private final AtomicInteger snapshotCalls = new AtomicInteger();
  private final AtomicInteger materialCalls = new AtomicInteger();
  private final AtomicInteger admittedCommands = new AtomicInteger();
  private final AtomicLong nextSequence = new AtomicLong(10);
  private final AtomicReference<String> materialSourceCommit = new AtomicReference<>();
  private final AtomicReference<String> materialTargetCommit = new AtomicReference<>();
  private final AtomicReference<Long> lastControlId = new AtomicReference<>();

  private SpaceAccess access;
  private HarnessTurnAuthorization authorization;
  private HarnessRuntime runtime;
  private WorkspaceVersions versions;
  private HostWorkspace hostWorkspace;
  private EnvironmentHostQueries hosts;
  private WorkspaceMergeMaterials materials;
  private HostStamp stamp;
  private ChatSpaceThreadOperations operations;
  private ChatSpaceMerges nodeA;
  private ChatSpaceMerges nodeB;
  private HarnessStore nativeHarnessStore;

  @BeforeAll
  static void migrate() {
    POSTGRES.start();
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    transactions = new JdbcTransactionManager(dataSource);
    jdbc = JdbcClient.create(dataSource);
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @BeforeEach
  void seedAndWire() {
    jdbc.sql("delete from durable_work where target_kind in ('WORKSPACE_MERGE', 'THREAD')")
        .update();
    actor = seedUser();
    agentId = ChatSpaceTestIds.nextId();
    selectedAgent.set(agentId);
    environmentId = ChatSpaceTestIds.nextId();
    spaceId = ChatSpaceTestIds.nextId();
    sessionId = ChatSpaceTestIds.nextId();
    jdbc.sql("insert into chat_space(id, title) values (:id, 'Merge space')")
        .param("id", spaceId)
        .update();
    jdbc.sql("insert into harness_session(id, title) values (:id, 'Merge session')")
        .param("id", sessionId)
        .update();
    rootEntry = insertEntry(null, "ROOT", "{}");
    sourceId = ChatSpaceTestIds.nextId();
    targetId = ChatSpaceTestIds.nextId();
    sourceHead = insertEntry(rootEntry, "TURN_START", "{\"ownerThreadId\":\"" + sourceId + "\"}");
    targetHead = insertEntry(rootEntry, "TURN_START", "{\"ownerThreadId\":\"" + targetId + "\"}");
    insertThread(sourceId, sourceHead, "source");
    insertThread(targetId, targetHead, "target");
    directories.put(
        sourceId,
        new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/source"));
    directories.put(
        targetId,
        new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/target"));
    configuredSnapshots.put(sourceId, SOURCE_SNAPSHOT);
    configuredSnapshots.put(targetId, TARGET_SNAPSHOT);
    stamp = new HostStamp(EnvironmentId.of(environmentId), UUID.randomUUID());

    access = mock(SpaceAccess.class);
    when(access.visiblePlacement(any(), any()))
        .thenAnswer(
            call ->
                revoked.get()
                    ? Optional.empty()
                    : Optional.of(new Placement(spaceId, environmentId, "/managed")));
    when(access.canUseEnv(any(), any(), any())).thenAnswer(call -> !revoked.get());

    authorization = mock(HarnessTurnAuthorization.class);
    when(authorization.lockStart(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              if (revoked.get()) {
                String code = revokeCode.get() == null ? "ACCESS_REVOKED" : revokeCode.get();
                throw DomainException.conflict(code, "revoked");
              }
              return new Grant(
                  actor, new TurnIdentity.Placement(environmentId, actor, "/managed"), spaceId);
            });

    runtime = mock(HarnessRuntime.class);
    when(runtime.findCurrentSettings(any()))
        .thenAnswer(
            call -> {
              if (changeAgentAfterPreRead.getAndSet(false)) {
                return Optional.of(new BranchSettings(ChatSpaceTestIds.nextId(), null));
              }
              return Optional.of(new BranchSettings(selectedAgent.get(), null));
            });
    when(runtime.isTreeConverged(any()))
        .thenAnswer(call -> !nonConverged.contains(call.getArgument(0)));

    ThreadWorkspaces threadWorkspaces = mock(ThreadWorkspaces.class);
    when(threadWorkspaces.find(any()))
        .thenAnswer(call -> Optional.ofNullable(directories.get(call.getArgument(0))));

    versions = new PostgresqlWorkspaceVersions(jdbc);

    hosts = mock(EnvironmentHostQueries.class);
    when(hosts.ready(EnvironmentId.of(environmentId))).thenReturn(Optional.of(stamp));

    hostWorkspace = mock(HostWorkspace.class);
    when(hostWorkspace.snapshot(any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              HostWorkspace.Target target = call.getArgument(0);
              UUID operationKey = call.getArgument(1);
              snapshotCalls.incrementAndGet();
              snapshotKeys.add(operationKey);
              String commit =
                  snapshotsByKey.computeIfAbsent(
                      operationKey, key -> configuredSnapshots.get(target.threadId()));
              if (target.threadId().equals(sourceId)
                  && loseLeaseOnSourceSnapshot.getAndSet(false)) {
                Long mergeId = activeMergeId();
                jdbc.sql(
                        "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_kind = :kind and target_id = :id")
                    .param("kind", ChatSpaceMerges.WORK_TYPE)
                    .param("id", mergeId)
                    .update();
              }
              return commit;
            });

    materials = mock(WorkspaceMergeMaterials.class);
    when(materials.prepare(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              materialCalls.incrementAndGet();
              materialSourceCommit.set(call.getArgument(4));
              materialTargetCommit.set(call.getArgument(7));
              RuntimeException failure = prepareFailure.get();
              if (failure != null) {
                throw failure;
              }
              if (revokeAfterMaterials.getAndSet(false)) {
                revoked.set(true);
                revokeCode.set("ACCESS_REVOKED");
              }
              return new Prepared(
                  "Merge prompt", "/managed-temp/merge-manifest.json", "0".repeat(40));
            });

    HarnessTurnSubmissionService submissions = mock(HarnessTurnSubmissionService.class);
    doAnswer(
            call -> {
              Long targetThread = call.getArgument(1);
              UUID commandKey = call.getArgument(2);
              HarnessTurnSubmissionService.MergeAcceptance acceptance = call.getArgument(7);
              if (expireLeaseBeforeAcceptance.getAndSet(false)) {
                expireWork(activeMergeId());
              }
              new TransactionTemplate(transactions)
                  .executeWithoutResult(
                      tx ->
                          acceptance.acceptInTransaction(
                              () -> {
                                assertTrue(
                                    TransactionSynchronizationManager.isActualTransactionActive());
                                admittedCommands.incrementAndGet();
                                Long controlId = ChatSpaceTestIds.nextId();
                                long sequence = nextSequence.getAndIncrement();
                                jdbc.sql(
                                        """
                                        insert into harness_thread_command
                                          (thread_id, sequence, kind, submitted_by_user_id, payload,
                                           key_kind, idempotency_key, request_hash)
                                        values (:thread, :sequence, 'USER_MESSAGE', :actor,
                                                jsonb_build_object('identity', cast(:control as text)),
                                                'MERGE', :commandKey, :hash)
                                        """)
                                    .param("thread", targetThread)
                                    .param("sequence", sequence)
                                    .param("actor", actor)
                                    .param("control", controlId)
                                    .param("commandKey", commandKey)
                                    .param("hash", "b".repeat(64))
                                    .update();
                                if (exerciseNativeLocksInAcceptance.get()) {
                                  nativeHarnessStore.transaction(
                                      storeTx -> {
                                        storeTx.threads().lockTree(targetThread);
                                        storeTx.threads().lock(targetThread);
                                        WorkTarget threadWork =
                                            new WorkTarget(WorkTargetType.THREAD, targetThread);
                                        storeTx.work().request(threadWork);
                                        storeTx.work().lock(threadWork);
                                        return null;
                                      });
                                }
                                lastControlId.set(controlId);
                                return new TurnReceipt(
                                    sessionId, targetThread, sequence, controlId);
                              }));
              return null;
            })
        .when(submissions)
        .submitWorkspaceMerge(any(), any(), any(), any(), any(), any(), any(), any());

    nativeHarnessStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource, transactions, ChatSpaceTestIds::nextId, mock(NotificationBus.class));
    operations = new ChatSpaceThreadOperations(jdbc);
    NotificationBus notifications = mock(NotificationBus.class);
    nodeA = service(notifications, threadWorkspaces, submissions);
    nodeB = service(notifications, threadWorkspaces, submissions);
  }

  private ChatSpaceMerges service(
      NotificationBus notifications,
      ThreadWorkspaces threadWorkspaces,
      HarnessTurnSubmissionService submissions) {
    return new ChatSpaceMerges(
        jdbc,
        transactions,
        notifications,
        access,
        authorization,
        runtime,
        threadWorkspaces,
        versions,
        hosts,
        hostWorkspace,
        materials,
        submissions,
        new ThreadOperationAdmission(jdbc, operations),
        operations,
        new ChatSpaceMergeStore(jdbc),
        new WorkspaceMergeRuntimeQuery(jdbc),
        ChatSpaceTestIds::nextId);
  }

  @Test
  void executionRevokedAfterMergeLockPreventsAdmission() {
    var workspaces = mock(ChatSpaceWorkspaces.class);
    var service = new ExecutionWorkspaces(workspaces, nodeA);
    Long executionId = ChatSpaceTestIds.nextId();
    var execution =
        new Execution(
            ChatSpaceTestIds.nextId(),
            actor,
            sessionId,
            sessionId,
            sourceId,
            spaceId,
            environmentId,
            "/managed/source",
            agentId);
    when(workspaces.validExecutionScope(execution, executionId))
        .thenReturn(true)
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              assertEquals(
                  "read committed",
                  jdbc.sql("show transaction_isolation").query(String.class).single());
              return false;
            });
    var failure =
        assertThrows(
            DomainException.class,
            () ->
                service.merge(
                    execution, executionId, targetId, UUID.randomUUID(), request("merge")));
    assertEquals("EXECUTION_FORBIDDEN", failure.reason());
    var checks = inOrder(workspaces, authorization);
    checks.verify(workspaces).validExecutionScope(execution, executionId);
    checks.verify(authorization).lockStart(actor, targetId, agentId, spaceId);
    checks.verify(workspaces).validExecutionScope(execution, executionId);
    assertEquals(0, occupancyRowsForSpace());
    assertTrue(nodeA.claim().isEmpty());
  }

  @Test
  void concurrentIdenticalRequestsShareOneMergeAndOccupancyBlocksReverse() throws Exception {
    UUID key = UUID.randomUUID();
    ChatSpaceMergeCreateDTO request = request("Adopt verified fixes");
    int workers = 10;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      CountDownLatch ready = new CountDownLatch(workers);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Long>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        boolean firstNode = i % 2 == 0;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, TimeUnit.SECONDS));
                  return (firstNode ? nodeA : nodeB)
                      .start(actor, spaceId, targetId, key, request)
                      .id();
                }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();
      List<Long> ids = new ArrayList<>();
      for (Future<Long> future : futures) {
        ids.add(future.get(20, TimeUnit.SECONDS));
      }
      assertEquals(1, ids.stream().distinct().count());
      Long mergeId = ids.getFirst();
      assertEquals(ChatSpaceMergeStatus.PREPARING, statusOf(mergeId).status());
      assertNull(statusOf(mergeId).sourceCommit());
      assertEquals(2L, occupancyCount(mergeId));
      assertEquals(1L, workCount(mergeId));

      assertEquals(mergeId, nodeB.start(actor, spaceId, targetId, key, request).id());
      DomainException changed =
          assertThrows(
              DomainException.class,
              () ->
                  nodeA.start(
                      actor,
                      spaceId,
                      targetId,
                      key,
                      new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "Other")));
      assertEquals("IDEMPOTENCY_KEY_REUSED", changed.reason());
      DomainException reverse =
          assertThrows(
              DomainException.class,
              () ->
                  nodeA.start(
                      actor,
                      spaceId,
                      sourceId,
                      UUID.randomUUID(),
                      new ChatSpaceMergeCreateDTO(targetId, targetHead, sourceHead, "Reverse")));
      assertEquals(ChatSpaceThreadOperations.CONFLICT_REASON, reverse.reason());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void simultaneousReverseAndBusyStaleHeadAgentOrPendingAdmissionGuards() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch start = new CountDownLatch(1);
      Future<Object> left =
          pool.submit(
              () -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                  return nodeA.start(
                      actor, spaceId, targetId, UUID.randomUUID(), request("B to A"));
                } catch (DomainException conflict) {
                  return conflict;
                }
              });
      Future<Object> right =
          pool.submit(
              () -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                  return nodeB.start(
                      actor,
                      spaceId,
                      sourceId,
                      UUID.randomUUID(),
                      new ChatSpaceMergeCreateDTO(targetId, targetHead, sourceHead, "A to B"));
                } catch (DomainException conflict) {
                  return conflict;
                }
              });
      start.countDown();
      List<Object> outcomes =
          List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
      assertEquals(1L, outcomes.stream().filter(ChatSpaceMergeDTO.class::isInstance).count());
      assertTrue(
          outcomes.stream()
              .filter(DomainException.class::isInstance)
              .map(DomainException.class::cast)
              .allMatch(error -> error.code() == DomainErrorCode.CONFLICT));
      jdbc.sql("delete from chat_space_thread_operation where space_id = :space")
          .param("space", spaceId)
          .update();

      nonConverged.add(sourceId);
      DomainException busy =
          assertThrows(DomainException.class, () -> startFresh(sourceHead, targetHead));
      assertEquals("WORKSPACE_THREAD_BUSY", busy.reason());
      nonConverged.remove(sourceId);

      DomainException stale =
          assertThrows(
              DomainException.class, () -> startFresh(ChatSpaceTestIds.nextId(), targetHead));
      assertEquals("TURN_HEAD_CHANGED", stale.reason());

      changeAgentAfterPreRead.set(true);
      DomainException agentChanged =
          assertThrows(DomainException.class, () -> startFresh(sourceHead, targetHead));
      assertEquals("TURN_SELECTION_CHANGED", agentChanged.reason());
      changeAgentAfterPreRead.set(false);

      insertCheckpoint(sourceHead, sourceId, null, null);
      DomainException pending =
          assertThrows(DomainException.class, () -> startFresh(sourceHead, targetHead));
      assertEquals("WORKSPACE_THREAD_BUSY", pending.reason());
      jdbc.sql("delete from workspace_checkpoint where turn_end_entry_id = :entry")
          .param("entry", sourceHead)
          .update();

      assertEquals(0L, occupancyRowsForSpace());
    } finally {
      pool.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"SETTINGS", "NOTIFICATION", "STOP", "ROOT"})
  void nonTurnEndHeadsUseRealHostSnapshotsOutsideTransactions(String headKind) {
    Long nonTurnEndHead =
        headKind.equals("ROOT")
            ? rootEntry
            : insertEntry(
                rootEntry,
                headKind,
                headKind.equals("STOP")
                    ? "{\"reason\":\"USER_STOP\"}"
                    : headKind.equals("NOTIFICATION")
                        ? "{\"kind\":\"JOB_WAIT_REMINDER\",\"waitReminder\":{\"elapsedMinutes\":0,\"jobs\":[{\"id\":\"1\",\"kind\":\"SHELL\",\"elapsedMinutes\":1}]}}"
                        : "{}");
    Long sourceNonTurn = insertEntry(rootEntry, "SETTINGS", "{}");
    setThreadHead(targetId, nonTurnEndHead, "RUNNABLE");
    setThreadHead(sourceId, sourceNonTurn, "RUNNABLE");
    Long sourceCut = sourceNonTurn;
    Long targetCut = nonTurnEndHead;

    ChatSpaceMergeDTO created =
        nodeA.start(
            actor,
            spaceId,
            targetId,
            UUID.randomUUID(),
            new ChatSpaceMergeCreateDTO(sourceId, sourceCut, targetCut, "Snapshot files"));
    assertNull(created.sourceCommit());
    assertEquals(0, snapshotCalls.get());

    runDueClaim(nodeA, created.id());
    ChatSpaceMergeDTO executing = statusOf(created.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, executing.status());
    assertEquals(SOURCE_SNAPSHOT, executing.sourceCommit());
    assertEquals(TARGET_SNAPSHOT, executing.targetBefore());
    assertEquals(SOURCE_SNAPSHOT, materialSourceCommit.get());
    assertEquals(TARGET_SNAPSHOT, materialTargetCommit.get());
    assertEquals(2, snapshotCalls.get());
    assertEquals(2L, snapshotKeys.stream().distinct().count());
  }

  @Test
  void ordinaryAdmissionAndMergeApplicantsSerializeOnCanonicalTreeLocksWithoutDeadlock()
      throws Exception {
    ThreadOperationAdmission admission = new ThreadOperationAdmission(jdbc, operations);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Long>> mergeFutures = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        ChatSpaceMerges node = i % 2 == 0 ? nodeA : nodeB;
        mergeFutures.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  try {
                    return node.start(actor, spaceId, targetId, UUID.randomUUID(), request("race"))
                        .id();
                  } catch (DomainException expectedConflict) {
                    assertEquals(DomainErrorCode.CONFLICT, expectedConflict.code());
                    return null;
                  }
                }));
      }
      List<Future<Integer>> ordinaryFutures = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        ordinaryFutures.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  int admitted = 0;
                  for (int round = 0; round < 10; round++) {
                    try {
                      new TransactionTemplate(transactions)
                          .executeWithoutResult(
                              tx -> {
                                admission.requireFree(targetId);
                                nativeHarnessStore.transaction(
                                    storeTx -> {
                                      storeTx.threads().lockTree(targetId);
                                      return null;
                                    });
                              });
                      admitted++;
                    } catch (DomainException occupied) {
                      assertEquals(DomainErrorCode.CONFLICT, occupied.code());
                    }
                  }
                  return admitted;
                }));
      }
      start.countDown();
      List<Long> winners = new ArrayList<>();
      for (Future<Long> future : mergeFutures) {
        Long id = future.get(20, TimeUnit.SECONDS);
        if (id != null) {
          winners.add(id);
        }
      }
      assertEquals(1, winners.size());
      for (Future<Integer> future : ordinaryFutures) {
        future.get(20, TimeUnit.SECONDS);
      }
      assertEquals(2L, occupancyCount(winners.getFirst()));
      assertThrows(DomainException.class, () -> admission.requireFree(targetId));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void mergeWorkLockDuringNativeTreeAndThreadWorkAdmissionDoesNotDeadlockWithOrdinaryWrites()
      throws Exception {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("lock race"));
    WorkClaim claim = nodeA.claim().orElseThrow();
    ThreadOperationAdmission admission = new ThreadOperationAdmission(jdbc, operations);
    exerciseNativeLocksInAcceptance.set(true);

    ExecutorService pool = Executors.newFixedThreadPool(5);
    try {
      CountDownLatch start = new CountDownLatch(1);
      Future<?> mergeFuture =
          pool.submit(
              () -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                nodeA.dispatch(claim);
                return null;
              });
      List<Future<Integer>> ordinary = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        ordinary.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  int attempts = 0;
                  for (int round = 0; round < 20; round++) {
                    try {
                      new TransactionTemplate(transactions)
                          .executeWithoutResult(
                              tx -> {
                                admission.requireFree(targetId);
                                nativeHarnessStore.transaction(
                                    storeTx -> {
                                      storeTx.threads().lockTree(targetId);
                                      return null;
                                    });
                              });
                      attempts++;
                    } catch (DomainException expectedOccupied) {
                      assertEquals(DomainErrorCode.CONFLICT, expectedOccupied.code());
                    }
                  }
                  return attempts;
                }));
      }
      start.countDown();
      mergeFuture.get(20, TimeUnit.SECONDS);
      for (Future<Integer> future : ordinary) {
        future.get(20, TimeUnit.SECONDS);
      }
      assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
      assertEquals(2L, occupancyCount(merge.id()));
      assertEquals(1L, admittedCommands.get());
      assertEquals(1L, threadWorkCount(targetId));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void staleLeaseCannotSnapshotDispatchSettleOrReleaseWhileOwnerConverges() {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Lease"));
    WorkClaim stale = nodeA.claim().orElseThrow();
    expireWork(merge.id());
    WorkClaim owner = nodeB.claim().orElseThrow();
    assertNotEquals(stale.leaseToken(), owner.leaseToken());

    nodeA.dispatch(stale);
    assertEquals(0, snapshotCalls.get());
    assertEquals(ChatSpaceMergeStatus.PREPARING, statusOf(merge.id()).status());
    assertEquals(2L, occupancyCount(merge.id()));

    nodeB.dispatch(owner);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
    Long controlId = lastControlId.get();
    Long t1End = appendModelBoundary(currentHead(targetId), controlId, "COMPLETED", null);
    insertCheckpoint(t1End, targetId, AFTER_COMMIT, null);
    setThreadHead(targetId, t1End, "RUNNABLE");

    // Even with a completed turn ready, the expired token cannot settle, reschedule or release.
    nodeA.dispatch(stale);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
    assertEquals(2L, occupancyCount(merge.id()));
    assertEquals(1L, workCount(merge.id()));

    makeDue(merge.id());
    WorkClaim currentClaim = nodeB.claim().orElseThrow();
    nodeB.dispatch(currentClaim);
    assertEquals(ChatSpaceMergeStatus.COMPLETED, statusOf(merge.id()).status());
    assertEquals(0L, occupancyCount(merge.id()));
    assertEquals(0L, workCount(merge.id()));
  }

  @Test
  void leaseLossMidSnapshotStopsFurtherHostWritesAndRetryReusesIdempotentKeys() {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Snapshot lease"));
    WorkClaim first = nodeA.claim().orElseThrow();
    loseLeaseOnSourceSnapshot.set(true);
    nodeA.dispatch(first);

    assertEquals(1, snapshotCalls.get());
    assertNull(statusOf(merge.id()).sourceCommit());
    assertEquals(ChatSpaceMergeStatus.PREPARING, statusOf(merge.id()).status());
    assertEquals(2L, occupancyCount(merge.id()));
    assertEquals(0, materialCalls.get());

    // Later external edits must not alter an already keyed snapshot on recovery.
    configuredSnapshots.put(sourceId, "9".repeat(40));
    WorkClaim second = nodeB.claim().orElseThrow();
    nodeB.dispatch(second);
    ChatSpaceMergeDTO executing = statusOf(merge.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, executing.status());
    assertEquals(SOURCE_SNAPSHOT, executing.sourceCommit());
    assertEquals(TARGET_SNAPSHOT, executing.targetBefore());
    assertEquals(3, snapshotCalls.get());
    assertEquals(snapshotKeys.get(0), snapshotKeys.get(1));
    assertNotEquals(snapshotKeys.get(0), snapshotKeys.get(2));
  }

  @Test
  void revocationBeforeMaterialsNeverReadsMaterialsAndReleasesAsOwner() {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Revoke check"));
    // Revoke source visibility without changing target authorization failure code first: verify
    // both.
    revoked.set(true);
    makeDue(merge.id());
    WorkClaim claim = nodeA.claim().orElseThrow();
    nodeA.dispatch(claim);
    assertEquals(0, materialCalls.get());
    assertEquals(ChatSpaceMergeStatus.FAILED, statusOf(merge.id()).status());
    assertEquals("ACCESS_REVOKED", statusOf(merge.id()).reason());
    assertEquals(0L, occupancyCount(merge.id()));
    assertEquals(0L, workCount(merge.id()));

    revoked.set(false);
    ChatSpaceMergeDTO agentMerge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Agent change"));
    selectedAgent.set(ChatSpaceTestIds.nextId());
    runDueClaim(nodeB, agentMerge.id());
    assertEquals(0, materialCalls.get());
    assertEquals(ChatSpaceMergeStatus.FAILED, statusOf(agentMerge.id()).status());
    assertEquals("TURN_SELECTION_CHANGED", statusOf(agentMerge.id()).reason());
    assertEquals(0L, occupancyCount(agentMerge.id()));
  }

  @Test
  void revocationAfterMaterialsAndBoundedUnknownRetryBothConverge() {
    ChatSpaceMergeDTO dispatchRevoked =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Revoke before dispatch"));
    revokeAfterMaterials.set(true);
    runDueClaim(nodeA, dispatchRevoked.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, statusOf(dispatchRevoked.id()).status());
    assertEquals("ACCESS_REVOKED", statusOf(dispatchRevoked.id()).reason());
    assertEquals(0L, admittedCommands.get());
    assertEquals(0L, occupancyCount(dispatchRevoked.id()));

    revoked.set(false);
    ChatSpaceMergeDTO unknownFault =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Unknown fault"));
    prepareFailure.set(new IllegalStateException("secret internal detail"));
    for (int attempt = 1; attempt <= ChatSpaceMerges.MAX_PREPARE_ATTEMPTS; attempt++) {
      runDueClaim(nodeA, unknownFault.id());
      if (attempt < ChatSpaceMerges.MAX_PREPARE_ATTEMPTS) {
        assertEquals(ChatSpaceMergeStatus.PREPARING, statusOf(unknownFault.id()).status());
      }
    }
    ChatSpaceMergeDTO failed = statusOf(unknownFault.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, failed.status());
    assertEquals("WORKSPACE_MERGE_PREPARE_FAILED", failed.reason());
    assertEquals(ChatSpaceMerges.MAX_PREPARE_ATTEMPTS, materialCalls.get() - 1);
    assertEquals(0L, occupancyCount(unknownFault.id()));
    assertEquals(0L, workCount(unknownFault.id()));
  }

  @Test
  void leaseLossInsideAcceptanceCallbackRollsBackCommandAndMergeTransition() {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("Atomic callback"));
    expireLeaseBeforeAcceptance.set(true);
    runDueClaim(nodeA, merge.id());
    assertEquals(ChatSpaceMergeStatus.PREPARING, statusOf(merge.id()).status());
    assertEquals(0L, admittedCommands.get());
    assertEquals(0L, commandRowCount(targetId));
    assertEquals(2L, occupancyCount(merge.id()));

    runDueClaim(nodeB, merge.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
    assertEquals(1L, admittedCommands.get());
    assertEquals(1L, commandRowCount(targetId));
    assertEquals(lastControlId.get(), controlIdOf(merge.id()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void latestContinuationOutcomeWinsAndIdleBeforeLaterTurnDoesNotSettle(boolean captured) {
    ChatSpaceMergeDTO merge = dispatchToExecuting("Multi turn");
    Long controlId = lastControlId.get();
    Long t1End = appendModelBoundary(currentHead(targetId), controlId, "COMPLETED", null);
    insertCheckpoint(t1End, targetId, AFTER_COMMIT, null);
    setThreadHead(targetId, t1End, "RUNNABLE");

    nonConverged.add(targetId);
    runDueClaim(nodeA, merge.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
    assertEquals(2L, occupancyCount(merge.id()));

    Long t2End = appendModelBoundary(t1End, controlId, "FAILED", "OUTPUT_TRUNCATED");
    insertCheckpoint(
        t2End, targetId, captured ? NEXT_COMMIT : null, captured ? null : "SNAPSHOT_FAILED");
    setThreadHead(targetId, t2End, "RUNNABLE");
    nonConverged.remove(targetId);
    runDueClaim(nodeB, merge.id());
    ChatSpaceMergeDTO failed = statusOf(merge.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, failed.status());
    assertEquals("OUTPUT_TRUNCATED", failed.reason());
    assertEquals(captured ? NEXT_COMMIT : null, failed.targetAfter());
    assertEquals(0L, occupancyCount(merge.id()));
  }

  /** 工具回合已成功但后续自动压缩失败：合并没有完成，不得沿用上一回合的成功结论。 */
  @Test
  void failedCompactionAfterASuccessfulTurnFailsTheMerge() {
    ChatSpaceMergeDTO merge = dispatchToExecuting("Compaction fails");
    Long controlId = lastControlId.get();
    Long turnEnd = appendModelBoundary(currentHead(targetId), controlId, "COMPLETED", null);
    insertCheckpoint(turnEnd, targetId, AFTER_COMMIT, null);
    Long compaction =
        insertEntry(
            turnEnd,
            "COMPACTION_START",
            "{\"ownerThreadId\":\"" + targetId + "\",\"identity\":\"" + controlId + "\"}");
    Long compactionEnd =
        insertEntry(
            compaction,
            "COMPACTION_END",
            "{\"compactionStartEntryId\":\""
                + compaction
                + "\",\"outcome\":\"FAILED\",\"continueModel\":false,\"reason\":\"TURN_FAILED\"}");
    setThreadHead(targetId, compactionEnd, "RUNNABLE");

    runCompletionClaim(nodeB, merge.id());

    ChatSpaceMergeDTO failed = statusOf(merge.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, failed.status());
    assertEquals("TURN_FAILED", failed.reason());
    assertEquals(AFTER_COMMIT, failed.targetAfter());
  }

  /** 本地 Agent 在进入模型回合前就启动失败：合并以原生终止事实为结论，不能因找不到回合结束而悬空。 */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void nativeLaunchFailureWithoutAMergeCheckpointDoesNotReportAnOldCommit(
      boolean previousCheckpoint) {
    if (previousCheckpoint) {
      targetHead = insertTurnEnd(targetHead, "COMPLETED", null);
      insertCheckpoint(targetHead, targetId, AFTER_COMMIT, null);
      setThreadHead(targetId, targetHead, "RUNNABLE");
    }
    ChatSpaceMergeDTO merge = dispatchToExecuting("Native launch fails");
    String anchor =
        "\"ownerThreadId\":\"" + targetId + "\",\"identity\":\"" + lastControlId.get() + "\"";
    Long launch =
        insertEntry(currentHead(targetId), "NATIVE_LAUNCH", "{" + anchor + ",\"input\":[]}");
    applyCommandToStart(merge.id(), launch);
    Long terminal =
        insertEntry(
            launch,
            "NATIVE_TERMINAL",
            "{"
                + anchor
                + ",\"status\":\"FAILED\",\"error\":{\"code\":\"INVALID_PLAN\",\"message\":\"x\"}}");
    setThreadHead(targetId, terminal, "RUNNABLE");

    runCompletionClaim(nodeB, merge.id());

    ChatSpaceMergeDTO failed = statusOf(merge.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, failed.status());
    assertEquals("INVALID_PLAN", failed.reason());
    assertNull(failed.targetAfter());
    assertEquals(2, snapshotCalls.get());
  }

  @Test
  void otherBranchHistoryCutOnSharedStartIsNotTakenAsTargetResult() {
    ChatSpaceMergeDTO merge = dispatchToExecuting("Branch cut isolation");
    Long controlId = lastControlId.get();
    Long mergeStart = insertTurnStart(currentHead(targetId), controlId);
    applyCommandToStart(merge.id(), mergeStart);
    Long targetEnd = insertTurnEnd(mergeStart, "COMPLETED", null);
    setThreadHead(targetId, targetEnd, "RUNNABLE");
    insertCheckpoint(targetEnd, targetId, AFTER_COMMIT, null);

    Long otherThread = ChatSpaceTestIds.nextId();
    Long otherHead = insertEntry(rootEntry, "SETTINGS", "{}");
    insertThread(otherThread, otherHead, "side-branch");
    // Side branch has a newer CANCELLED/HISTORY_CUT entry pointing to the shared TURN_START.
    Long sideCut = insertTurnEnd(mergeStart, "CANCELLED", "HISTORY_CUT");
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", sideCut)
        .param("id", otherThread)
        .update();
    directories.put(
        otherThread,
        new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/side"));

    runCompletionClaim(nodeA, merge.id());
    ChatSpaceMergeDTO completed = statusOf(merge.id());
    assertEquals(ChatSpaceMergeStatus.COMPLETED, completed.status());
    assertEquals(AFTER_COMMIT, completed.targetAfter());
    assertNull(completed.reason());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void nonModelStopBetweenTurnsAndPreFirstTurnCancellationSettleAsStopped(boolean hasStopBoundary) {
    ChatSpaceMergeDTO first = dispatchToExecuting("Stop after T1");
    Long controlId = lastControlId.get();
    Long t1End = appendModelBoundary(currentHead(targetId), controlId, "COMPLETED", null);
    insertCheckpoint(t1End, targetId, AFTER_COMMIT, null);
    Long stopBetween = insertEntry(t1End, "STOP", "{\"reason\":\"USER_STOP\"}");
    setThreadHead(targetId, stopBetween, "STOPPED");

    runCompletionClaim(nodeB, first.id());
    ChatSpaceMergeDTO stopped = statusOf(first.id());
    assertEquals(ChatSpaceMergeStatus.STOPPED, stopped.status());
    assertEquals("USER_STOP", stopped.reason());
    assertEquals(AFTER_COMMIT, stopped.targetAfter());

    // Target head is itself a non-TURN_END STOP entry for the next merge.
    Long currentSourceHead = currentHead(sourceId);
    Long currentTargetHead = currentHead(targetId);
    ChatSpaceMergeDTO second =
        nodeA.start(
            actor,
            spaceId,
            targetId,
            UUID.randomUUID(),
            new ChatSpaceMergeCreateDTO(
                sourceId, currentSourceHead, currentTargetHead, "Stop before first turn"));
    runDueClaim(nodeA, second.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(second.id()).status());

    UUID stopRequest = UUID.randomUUID();
    Long cancelStop =
        hasStopBoundary
            ? insertEntry(currentTargetHead, "STOP", "{\"reason\":\"USER_STOP\"}")
            : null;
    jdbc.sql(
            """
            insert into harness_thread_stop_receipt
              (thread_id, stop_request_id, root_thread_id, root_stop_request_id, stop_boundary_entry_id, cancel_reason)
            values (:thread, :request, :thread, :request, :entry, 'USER')
            """)
        .param("thread", targetId)
        .param("request", stopRequest)
        .param("entry", cancelStop)
        .update();
    jdbc.sql(
            """
            update harness_thread_command
            set cancelled_at = statement_timestamp(), stop_request_id = :stopRequest
            where thread_id = :thread and idempotency_key = :commandKey and applied_entry_id is null
            """)
        .param("stopRequest", stopRequest)
        .param("thread", targetId)
        .param("commandKey", ChatSpaceMerges.commandKeyForMerge(second.id()))
        .update();
    if (cancelStop != null) {
      setThreadHead(targetId, cancelStop, "STOPPED");
    }

    runCompletionClaim(nodeA, second.id());
    ChatSpaceMergeDTO cancelledBeforeTurn = statusOf(second.id());
    assertEquals(ChatSpaceMergeStatus.STOPPED, cancelledBeforeTurn.status());
    assertEquals("USER_STOP", cancelledBeforeTurn.reason());
    assertEquals(hasStopBoundary ? TARGET_SNAPSHOT : null, cancelledBeforeTurn.targetAfter());
    assertEquals(4, snapshotCalls.get());
    assertEquals(0L, occupancyCount(second.id()));
  }

  @Test
  void terminalStatusQueryAndPostReplayDoNotRestartMerge() {
    UUID key = UUID.randomUUID();
    ChatSpaceMergeCreateDTO body = request("Query and replay");
    ChatSpaceMergeDTO merge = nodeA.start(actor, spaceId, targetId, key, body);
    runDueClaim(nodeA, merge.id());
    Long controlId = lastControlId.get();
    Long end = appendModelBoundary(currentHead(targetId), controlId, "COMPLETED", null);
    insertCheckpoint(end, targetId, AFTER_COMMIT, null);
    runDueClaim(nodeB, merge.id());
    assertEquals(ChatSpaceMergeStatus.COMPLETED, statusOf(merge.id()).status());

    var sourceView = nodeB.status(actor, spaceId, sourceId);
    assertNull(sourceView.active());
    assertEquals(merge.id(), sourceView.last().id());
    var targetView = nodeA.status(actor, spaceId, targetId);
    assertNull(targetView.active());
    assertEquals(merge.id(), targetView.last().id());

    ChatSpaceMergeDTO replay = nodeA.start(actor, spaceId, targetId, key, body);
    assertEquals(ChatSpaceMergeStatus.COMPLETED, replay.status());
    when(access.canUseEnv(any(), any(), any())).thenReturn(false);
    assertThrows(DomainException.class, () -> nodeB.status(actor, spaceId, sourceId));
    assertThrows(DomainException.class, () -> nodeA.start(actor, spaceId, targetId, key, body));
    assertEquals(1L, admittedCommands.get());
  }

  @Test
  void schemaShaStatusAndCompositeForeignKeysProtectRowsAndDeepDeleteCascades() {
    ChatSpaceMergeDTO merge =
        nodeA.start(actor, spaceId, targetId, UUID.randomUUID(), request("DB"));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.sql("update chat_space_merge set source_commit = 'not-a-sha' where id = :id")
                .param("id", merge.id())
                .update());
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.sql("update chat_space_merge set status = 'EXECUTING' where id = :id")
                .param("id", merge.id())
                .update());
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.sql("update chat_space_merge set request_hash = 'bad' where id = :id")
                .param("id", merge.id())
                .update());

    Long otherSession = ChatSpaceTestIds.nextId();
    jdbc.sql("insert into harness_session(id, title) values (:id, 'Other session')")
        .param("id", otherSession)
        .update();
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.sql("update chat_space_merge set session_id = :session where id = :id")
                .param("session", otherSession)
                .param("id", merge.id())
                .update());
    jdbc.sql("delete from harness_thread where id = :id").param("id", targetId).update();
    assertEquals(0L, rowCountOfMerge(merge.id()));
    jdbc.sql("delete from harness_thread where id = :id").param("id", sourceId).update();
    assertEquals(0L, occupancyCount(merge.id()));
  }

  private ChatSpaceMergeDTO dispatchToExecuting(String instructions) {
    ChatSpaceMergeDTO merge =
        nodeA.start(
            actor,
            spaceId,
            targetId,
            UUID.randomUUID(),
            new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, instructions));
    runDueClaim(nodeA, merge.id());
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(merge.id()).status());
    return merge;
  }

  private void runDueClaim(ChatSpaceMerges node, Long mergeId) {
    makeDue(mergeId);
    WorkClaim claim = node.claim().orElseThrow();
    assertEquals(mergeId, claim.targetId());
    node.dispatch(claim);
  }

  private void runCompletionClaim(ChatSpaceMerges node, Long mergeId) {
    makeDue(mergeId);
    WorkClaim claim = node.claim().orElseThrow();
    assertEquals(mergeId, claim.targetId());
    node.dispatch(claim);
  }

  private Long appendModelBoundary(Long parent, Long controlId, String outcome, String reason) {
    Long start = insertTurnStart(parent, controlId);
    applyCommandToStart(activeMergeId(), start);
    Long end = insertTurnEnd(start, outcome, reason);
    setThreadHead(targetId, end, "RUNNABLE");
    return end;
  }

  private void applyCommandToStart(Long mergeId, Long startEntry) {
    jdbc.sql(
            """
            update harness_thread_command set applied_entry_id = :entry, payload = null
            where thread_id = :thread and idempotency_key = :commandKey and applied_entry_id is null
            """)
        .param("entry", startEntry)
        .param("thread", targetId)
        .param("commandKey", ChatSpaceMerges.commandKeyForMerge(mergeId))
        .update();
  }

  private Long insertTurnStart(Long parent, Long controlId) {
    return insertEntryJson(
        parent,
        "TURN_START",
        """
        jsonb_build_object('ownerThreadId', cast(:thread as text),
                           'identity', cast(:control as text))
        """,
        Map.of("thread", targetId, "control", controlId));
  }

  private Long insertTurnEnd(Long turnStart, String outcome, String reason) {
    Long id = ChatSpaceTestIds.nextId();
    jdbc.sql(
            """
            insert into harness_entry
              (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
            values (:id, :session, :parent, 'TURN_END',
                    jsonb_build_object('turnStartEntryId', cast(:start as text), 'outcome', :outcome)
                      || case when cast(:reason as text) is null then '{}'::jsonb
                              else jsonb_build_object('reason', cast(:reason as text)) end,
                    1, 0)
            """)
        .param("id", id)
        .param("session", sessionId)
        .param("parent", turnStart)
        .param("start", turnStart)
        .param("outcome", outcome)
        .param("reason", reason)
        .update();
    return id;
  }

  private void insertCheckpoint(Long entryId, Long threadId, String commit, String missing) {
    jdbc.sql(
            """
            insert into workspace_checkpoint
              (session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id,
               commit_id, unavailable_reason)
            values (:session, :entry, :thread, :environment, :daemon, :commit, :missing)
            """)
        .param("session", sessionId)
        .param("entry", entryId)
        .param("thread", threadId)
        .param("environment", environmentId)
        .param("daemon", stamp.daemonInstanceId())
        .param("commit", commit)
        .param("missing", missing)
        .update();
  }

  private Long currentHead(Long thread) {
    return jdbc.sql("select head_entry_id from harness_thread where id = :id")
        .param("id", thread)
        .query(Long.class)
        .single();
  }

  private void setThreadHead(Long thread, Long head, String executionControl) {
    jdbc.sql(
            """
            update harness_thread
            set head_entry_id = :head, execution_control = :control,
                version = version + 1, updated_at = current_timestamp
            where id = :id
            """)
        .param("head", head)
        .param("control", executionControl)
        .param("id", thread)
        .update();
  }

  private Long insertEntry(Long parent, String kind, String json) {
    Long id = ChatSpaceTestIds.nextId();
    jdbc.sql(
            """
            insert into harness_entry
              (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
            values (:id, :session, :parent, :kind, cast(:json as jsonb), 0, 0)
            """)
        .param("id", id)
        .param("session", sessionId)
        .param("parent", parent)
        .param("kind", kind)
        .param("json", json)
        .update();
    return id;
  }

  private Long insertEntryJson(
      Long parent, String kind, String sqlExpression, Map<String, Object> params) {
    Long id = ChatSpaceTestIds.nextId();
    var spec =
        jdbc.sql(
            """
        insert into harness_entry
          (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
        values (:id, :session, :parent, :kind, %s, 1, 0)
        """
                .formatted(sqlExpression));
    spec =
        spec.param("id", id)
            .param("session", sessionId)
            .param("parent", parent)
            .param("kind", kind);
    for (var entry : params.entrySet()) {
      spec = spec.param(entry.getKey(), entry.getValue());
    }
    spec.update();
    return id;
  }

  private void insertThread(Long id, Long head, String name) {
    jdbc.sql(
            """
            insert into harness_thread
              (id, session_id, head_entry_id, request_hash, name, root_thread_id, kind,
               execution_control, next_command_sequence, version)
            values (:id, :session, :head, :hash, :name, :id, 'USER', 'RUNNABLE', 1, 0)
            """)
        .param("id", id)
        .param("session", sessionId)
        .param("head", head)
        .param("hash", "a".repeat(64))
        .param("name", name)
        .update();
  }

  private Long seedUser() {
    Long id = ChatSpaceTestIds.nextId();
    String username = "u" + id;
    jdbc.sql(
            "insert into studio_user(id, username, password_hash, role) values (:id, :name, 'x', 'USER')")
        .param("id", id)
        .param("name", username)
        .update();
    return id;
  }

  private ChatSpaceMergeCreateDTO request(String instructions) {
    return new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, instructions);
  }

  private ChatSpaceMergeDTO startFresh(Long sourceHeadEntry, Long targetHeadEntry) {
    return nodeA.start(
        actor,
        spaceId,
        targetId,
        UUID.randomUUID(),
        new ChatSpaceMergeCreateDTO(sourceId, sourceHeadEntry, targetHeadEntry, "Fresh merge"));
  }

  private Long activeMergeId() {
    return jdbc.sql(
            "select id from chat_space_merge where space_id = :space and status in ('PREPARING', 'EXECUTING') order by created_at desc, id desc limit 1")
        .param("space", spaceId)
        .query(Long.class)
        .single();
  }

  private void expireWork(Long mergeId) {
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", mergeId)
        .update();
  }

  private void makeDue(Long mergeId) {
    jdbc.sql(
            "update durable_work set available_at = statement_timestamp() - interval '1 second' where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", mergeId)
        .update();
  }

  private Long controlIdOf(Long mergeId) {
    return jdbc.sql("select control_id from chat_space_merge where id = :id")
        .param("id", mergeId)
        .query(Long.class)
        .single();
  }

  private long commandRowCount(Long thread) {
    return jdbc.sql("select count(*) from harness_thread_command where thread_id = :thread")
        .param("thread", thread)
        .query(Long.class)
        .single();
  }

  private long rowCountOfMerge(Long id) {
    return jdbc.sql("select count(*) from chat_space_merge where id = :id")
        .param("id", id)
        .query(Long.class)
        .single();
  }

  private ChatSpaceMergeDTO statusOf(Long id) {
    return jdbc.sql(
            "select status, source_commit, target_before, target_after, reason from chat_space_merge where id = :id")
        .param("id", id)
        .query(
            (rs, row) ->
                new ChatSpaceMergeDTO(
                    id,
                    sourceId,
                    targetId,
                    ChatSpaceMergeStatus.valueOf(rs.getString("status")),
                    rs.getString("source_commit"),
                    rs.getString("target_before"),
                    rs.getString("target_after"),
                    rs.getString("reason")))
        .single();
  }

  private long occupancyCount(Long operationId) {
    return jdbc.sql(
            "select count(*) from chat_space_thread_operation where operation_id = :operation")
        .param("operation", operationId)
        .query(Long.class)
        .single();
  }

  private long occupancyRowsForSpace() {
    return jdbc.sql("select count(*) from chat_space_thread_operation where space_id = :space")
        .param("space", spaceId)
        .query(Long.class)
        .single();
  }

  private long threadWorkCount(Long threadId) {
    return jdbc.sql(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = :id")
        .param("id", threadId)
        .query(Long.class)
        .single();
  }

  private long workCount(Long id) {
    return jdbc.sql(
            "select count(*) from durable_work where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", id)
        .query(Long.class)
        .single();
  }
}
