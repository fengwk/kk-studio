package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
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
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatusDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization.Grant;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Real PostgreSQL coverage for merge occupancy, idempotency, lease recovery and convergence. */
@Testcontainers
class ChatSpaceMergesPostgresTest {
  private static final String SOURCE_COMMIT = "1".repeat(40);
  private static final String TARGET_COMMIT = "2".repeat(40);
  private static final String AFTER_COMMIT = "3".repeat(40);

  @Container
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

  private static DriverManagerDataSource dataSource;
  private static PlatformTransactionManager transactions;
  private static JdbcClient jdbc;

  private UUID actor;
  private UUID agentId;
  private UUID spaceId;
  private UUID sessionId;
  private UUID environmentId;
  private UUID sourceId;
  private UUID targetId;
  private UUID sourceHead;
  private UUID targetHead;
  private UUID rootEntry;

  private final Map<UUID, Directory> directories = new ConcurrentHashMap<>();
  private final Map<UUID, String> commits = new ConcurrentHashMap<>();
  private final Set<UUID> nonIdle = ConcurrentHashMap.newKeySet();
  private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean revoked = new AtomicBoolean();
  private final AtomicReference<RuntimeException> prepareFailure = new AtomicReference<>();
  private final AtomicReference<TurnReceipt> harnessReceipt = new AtomicReference<>();
  private final AtomicLong acceptedTurns = new AtomicLong();
  private final AtomicLong nextSequence = new AtomicLong(10);

  private SpaceAccess access;
  private HarnessTurnAuthorization authorization;
  private HarnessRuntime runtime;
  private WorkspaceVersions versions;
  private WorkspaceMergeMaterials materials;
  private EnvironmentHostQueries hosts;
  private ChatSpaceThreadOperations operations;
  private ChatSpaceMerges nodeA;
  private ChatSpaceMerges nodeB;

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
    jdbc.sql("delete from durable_work where target_kind = 'WORKSPACE_MERGE'").update();
    actor = seedUser();
    agentId = UUID.randomUUID();
    environmentId = UUID.randomUUID();
    spaceId = UUID.randomUUID();
    sessionId = UUID.randomUUID();
    jdbc.sql("insert into chat_space(id, title) values (:id, 'Merge space')")
        .param("id", spaceId)
        .update();
    jdbc.sql("insert into harness_session(id, title) values (:id, 'Merge session')")
        .param("id", sessionId)
        .update();
    rootEntry = insertEntry(null, "ROOT", "{}");
    sourceId = UUID.randomUUID();
    targetId = UUID.randomUUID();
    sourceHead = insertThreadEntry(sourceId);
    targetHead = insertThreadEntry(targetId);
    insertThread(sourceId, sourceHead, "source");
    insertThread(targetId, targetHead, "target");
    directories.put(
        sourceId,
        new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/source"));
    directories.put(
        targetId,
        new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/target"));
    commits.put(sourceHead, SOURCE_COMMIT);
    commits.put(targetHead, TARGET_COMMIT);

    access = mock(SpaceAccess.class);
    when(access.visiblePlacement(any(), eq(sessionId)))
        .thenAnswer(
            call ->
                revoked.get()
                    ? Optional.empty()
                    : Optional.of(new Placement(spaceId, environmentId, "/managed/source")));
    when(access.canUseEnv(any(), eq(environmentId), eq(spaceId)))
        .thenAnswer(call -> !revoked.get());

    authorization = mock(HarnessTurnAuthorization.class);
    when(authorization.lockStart(any(), any(), any(), eq(spaceId)))
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              if (revoked.get()) {
                throw DomainException.notFound("thread");
              }
              return new Grant(
                  actor,
                  new TurnIdentity.Placement(environmentId, actor, "/managed/target"),
                  spaceId);
            });

    runtime = mock(HarnessRuntime.class);
    when(runtime.findCurrentSettings(any()))
        .thenReturn(Optional.of(new BranchSettings(agentId, null)));
    when(runtime.isTreeConverged(any())).thenAnswer(call -> !nonIdle.contains(call.getArgument(0)));

    ThreadWorkspaces threadWorkspaces = mock(ThreadWorkspaces.class);
    when(threadWorkspaces.find(any()))
        .thenAnswer(call -> Optional.ofNullable(directories.get(call.getArgument(0))));

    versions = mock(WorkspaceVersions.class);
    when(versions.findCommit(eq(sessionId), any()))
        .thenAnswer(call -> Optional.ofNullable(commits.get(call.getArgument(1))));
    when(versions.findMissingReason(eq(sessionId), any())).thenReturn(Optional.empty());
    when(versions.isPending(any())).thenAnswer(call -> pending.contains(call.getArgument(0)));

    hosts = mock(EnvironmentHostQueries.class);
    when(hosts.ready(EnvironmentId.of(environmentId)))
        .thenReturn(Optional.of(new HostStamp(EnvironmentId.of(environmentId), UUID.randomUUID())));

    materials = mock(WorkspaceMergeMaterials.class);
    when(materials.prepare(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              RuntimeException failure = prepareFailure.get();
              if (failure != null) {
                throw failure;
              }
              return new Prepared(
                  "Merge prompt", "/managed-temp/merge-manifest.json", "0".repeat(40));
            });

    HarnessTurnSubmissionService submissions = mock(HarnessTurnSubmissionService.class);
    when(submissions.submitWorkspaceMerge(
            any(), eq(targetId), any(), eq(targetHead), eq(agentId), any(), any(), any()))
        .thenAnswer(
            call -> {
              HarnessTurnSubmissionService.MergeAcceptance acceptance = call.getArgument(7);
              return new TransactionTemplate(transactions)
                  .execute(
                      tx ->
                          acceptance.acceptInTransaction(
                              () -> {
                                acceptedTurns.incrementAndGet();
                                TurnReceipt receipt =
                                    new TurnReceipt(
                                        sessionId,
                                        targetId,
                                        nextSequence.getAndIncrement(),
                                        UUID.randomUUID());
                                harnessReceipt.set(receipt);
                                return receipt;
                              }));
            });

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
        access,
        authorization,
        notifications,
        provider(HarnessRuntime.class, runtime),
        provider(ThreadWorkspaces.class, threadWorkspaces),
        provider(WorkspaceVersions.class, versions),
        provider(EnvironmentHostQueries.class, hosts),
        provider(WorkspaceMergeMaterials.class, materials),
        provider(HarnessTurnSubmissionService.class, submissions),
        operations);
  }

  @Test
  void concurrentSameKeyIsIdempotentAndChangedPayloadOrOccupancyConflicts() throws Exception {
    UUID key = UUID.randomUUID();
    ChatSpaceMergeCreateDTO request =
        new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "Adopt verified fixes");
    int workers = 10;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      CountDownLatch ready = new CountDownLatch(workers);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<UUID>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        boolean firstNode = i % 2 == 0;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, TimeUnit.SECONDS));
                  ChatSpaceMerges service = firstNode ? nodeA : nodeB;
                  return service.start(actor, spaceId, targetId, key, request).id();
                }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();
      List<UUID> ids = new ArrayList<>();
      for (Future<UUID> future : futures) {
        ids.add(future.get(20, TimeUnit.SECONDS));
      }
      assertEquals(1, ids.stream().distinct().count());
      UUID mergeId = ids.getFirst();
      assertEquals(1L, mergeCount(spaceId));
      assertEquals(2L, occupancyCount(mergeId));
      assertEquals(1L, workCount(mergeId));

      ChatSpaceMergeDTO replay = nodeB.start(actor, spaceId, targetId, key, request);
      assertEquals(mergeId, replay.id());
      assertEquals(ChatSpaceMergeStatus.PREPARING, replay.status());

      DomainException changed =
          assertThrows(
              DomainException.class,
              () ->
                  nodeA.start(
                      actor,
                      spaceId,
                      targetId,
                      key,
                      new ChatSpaceMergeCreateDTO(
                          sourceId, sourceHead, targetHead, "Different instructions")));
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
                      new ChatSpaceMergeCreateDTO(
                          targetId, targetHead, sourceHead, "Reverse direction")));
      assertEquals(DomainErrorCode.CONFLICT, reverse.code());
      assertEquals(1L, mergeCount(spaceId));
      assertEquals(2L, occupancyCount(mergeId));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void simultaneousReverseRequestsHaveOneWinnerAndAdmissionRejectsBusyStaleOrUnmanaged()
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch start = new CountDownLatch(1);
      Future<Object> left =
          pool.submit(
              () -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                  return nodeA.start(
                      actor,
                      spaceId,
                      targetId,
                      UUID.randomUUID(),
                      new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "B to A"));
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
      long wins = outcomes.stream().filter(ChatSpaceMergeDTO.class::isInstance).count();
      assertEquals(1L, wins);
      assertTrue(
          outcomes.stream()
              .filter(DomainException.class::isInstance)
              .map(DomainException.class::cast)
              .allMatch(error -> error.code() == DomainErrorCode.CONFLICT));
      assertEquals(1L, mergeCount(spaceId));

      // Release the winning occupancy to exercise the remaining admission guards independently.
      jdbc.sql("delete from chat_space_thread_operation where space_id = :space")
          .param("space", spaceId)
          .update();
      jdbc.sql(
              "delete from durable_work where target_kind = :kind and target_id in (select id from chat_space_merge where space_id = :space)")
          .param("kind", ChatSpaceMerges.WORK_TYPE)
          .param("space", spaceId)
          .update();

      nonIdle.add(sourceId);
      DomainException busy =
          assertThrows(DomainException.class, () -> startFresh(sourceHead, targetHead));
      assertEquals("WORKSPACE_THREAD_BUSY", busy.reason());
      nonIdle.remove(sourceId);

      DomainException stale =
          assertThrows(DomainException.class, () -> startFresh(UUID.randomUUID(), targetHead));
      assertEquals("TURN_HEAD_CHANGED", stale.reason());

      directories.put(
          sourceId, new Directory(sessionId, environmentId, WorkspaceMode.EXISTING, "/existing"));
      DomainException unmanaged =
          assertThrows(DomainException.class, () -> startFresh(sourceHead, targetHead));
      assertEquals("WORKSPACE_MERGE_UNSUPPORTED", unmanaged.reason());
      directories.put(
          sourceId,
          new Directory(sessionId, environmentId, WorkspaceMode.MANAGED, "/managed/source"));

      assertThrows(
          DomainException.class,
          () ->
              nodeA.start(
                  actor,
                  spaceId,
                  targetId,
                  UUID.randomUUID(),
                  new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "x".repeat(8193))));
      assertEquals(0L, occupancyRowsForSpace());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void expiredLeaseDuplicateDeliveryAndTargetStopConvergeWithoutPrematureRelease() {
    ChatSpaceMergeCreateDTO request =
        new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "Integrate B into A");
    UUID key = UUID.randomUUID();
    ChatSpaceMergeDTO preparing = nodeA.start(actor, spaceId, targetId, key, request);
    assertEquals(ChatSpaceMergeStatus.PREPARING, preparing.status());
    assertEquals(preparing.id(), nodeB.status(actor, spaceId, sourceId).active().id());

    WorkClaim staleClaim = nodeA.claim().orElseThrow();
    jdbc.sql(
            "update durable_work set lease_token = gen_random_uuid(), lease_until = statement_timestamp() - interval '1 second' where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", preparing.id())
        .update();
    WorkClaim recoveryClaim = nodeB.claim().orElseThrow();
    nodeB.dispatch(recoveryClaim);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(preparing.id()).status());
    assertEquals(1L, acceptedTurns.get());

    // The pre-expiry worker finishes late: it observes EXECUTING and cannot start another turn.
    nodeA.dispatch(staleClaim);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(preparing.id()).status());
    assertEquals(1L, acceptedTurns.get());
    assertEquals(2L, occupancyCount(preparing.id()));

    UUID turnId = harnessReceipt.get().turnId();
    UUID turnEnd = insertCompletedBoundary(turnId, "STOPPED", "USER_STOP");
    commits.put(turnEnd, AFTER_COMMIT);

    pending.add(targetId);
    makeDueAndDispatch(preparing.id(), nodeB);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(preparing.id()).status());
    assertEquals(2L, occupancyCount(preparing.id()));

    pending.remove(targetId);
    nonIdle.add(targetId);
    makeDueAndDispatch(preparing.id(), nodeA);
    assertEquals(ChatSpaceMergeStatus.EXECUTING, statusOf(preparing.id()).status());
    assertEquals(2L, occupancyCount(preparing.id()));

    nonIdle.remove(targetId);
    makeDueAndDispatch(preparing.id(), nodeB);
    ChatSpaceMergeDTO stopped = statusOf(preparing.id());
    assertEquals(ChatSpaceMergeStatus.STOPPED, stopped.status());
    assertEquals("USER_STOP", stopped.reason());
    assertEquals(AFTER_COMMIT, stopped.targetAfter());
    assertEquals(0L, occupancyCount(preparing.id()));
    assertEquals(0L, workCount(preparing.id()));

    ChatSpaceMergeStatusDTO byTarget = nodeA.status(actor, spaceId, targetId);
    assertNull(byTarget.active());
    assertEquals(preparing.id(), byTarget.last().id());
    assertEquals(preparing.id(), nodeA.status(actor, spaceId, sourceId).last().id());
    ChatSpaceMergeDTO terminalReplay = nodeA.start(actor, spaceId, targetId, key, request);
    assertEquals(ChatSpaceMergeStatus.STOPPED, terminalReplay.status());
    assertEquals(1L, acceptedTurns.get());

    // The shared occupancy class also serves WORKSPACE_REBUILD callers and releases idempotently.
    UUID rebuildId = UUID.randomUUID();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            tx -> {
              operations.requireFree(sourceId);
              operations.acquire(actor, spaceId, rebuildId, "WORKSPACE_REBUILD", List.of(sourceId));
            });
    operations.requireFree(targetId);
    DomainException occupied =
        assertThrows(DomainException.class, () -> operations.requireFree(sourceId));
    assertEquals(ChatSpaceThreadOperations.CONFLICT_REASON, occupied.reason());
    operations.release(rebuildId);
    operations.release(rebuildId);
    operations.requireFree(sourceId);
  }

  @Test
  void materialFailureAndMidPreparationRevocationAreRecordedAndReleaseOccupancy() {
    UUID firstKey = UUID.randomUUID();
    ChatSpaceMergeDTO first =
        nodeA.start(
            actor,
            spaceId,
            targetId,
            firstKey,
            new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "First"));
    prepareFailure.set(
        DomainException.conflict("WORKSPACE_COMMIT_UNAVAILABLE", "sensitive host detail"));
    makeDueAndDispatch(first.id(), nodeB);
    ChatSpaceMergeDTO failed = statusOf(first.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, failed.status());
    assertEquals("WORKSPACE_COMMIT_UNAVAILABLE", failed.reason());
    assertEquals(0L, acceptedTurns.get());
    assertEquals(0L, occupancyCount(first.id()));
    assertEquals(0L, workCount(first.id()));
    assertEquals(
        ChatSpaceMergeStatus.FAILED,
        nodeA
            .start(
                actor,
                spaceId,
                targetId,
                firstKey,
                new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "First"))
            .status());

    prepareFailure.set(null);
    ChatSpaceMergeDTO second =
        nodeA.start(
            actor,
            spaceId,
            targetId,
            UUID.randomUUID(),
            new ChatSpaceMergeCreateDTO(sourceId, sourceHead, targetHead, "Second"));
    revoked.set(true);
    makeDueAndDispatch(second.id(), nodeA);
    ChatSpaceMergeDTO revokedFailure = statusOf(second.id());
    assertEquals(ChatSpaceMergeStatus.FAILED, revokedFailure.status());
    assertNotNull(revokedFailure.reason());
    assertTrue(revokedFailure.reason().matches("[A-Z0-9]+(_[A-Z0-9]+)*"));
    assertEquals(0L, acceptedTurns.get());
    assertEquals(0L, occupancyRowsForSpace());
    assertEquals(0L, workCount(second.id()));
  }

  private ChatSpaceMergeDTO startFresh(UUID sourceHeadEntry, UUID targetHeadEntry) {
    return nodeA.start(
        actor,
        spaceId,
        targetId,
        UUID.randomUUID(),
        new ChatSpaceMergeCreateDTO(sourceId, sourceHeadEntry, targetHeadEntry, "Fresh merge"));
  }

  private void makeDueAndDispatch(UUID mergeId, ChatSpaceMerges node) {
    jdbc.sql(
            "update durable_work set available_at = statement_timestamp() - interval '1 second' where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", mergeId)
        .update();
    WorkClaim claim = node.claim().orElseThrow();
    assertEquals(mergeId, claim.targetId());
    node.dispatch(claim);
  }

  private ChatSpaceMergeDTO statusOf(UUID id) {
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

  private UUID insertCompletedBoundary(UUID turnId, String outcome, String reason) {
    UUID startEntry = UUID.randomUUID();
    UUID endEntry = UUID.randomUUID();
    jdbc.sql(
            """
            insert into harness_entry
              (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
            values (:id, :session, :parent, 'TURN_START',
                    jsonb_build_object('ownerThreadId', cast(:thread as text),
                                       'identity', jsonb_build_object('turnId', cast(:turn as text))),
                    1, 0)
            """)
        .param("id", startEntry)
        .param("session", sessionId)
        .param("parent", targetHead)
        .param("thread", targetId)
        .param("turn", turnId)
        .update();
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
        .param("id", endEntry)
        .param("session", sessionId)
        .param("parent", startEntry)
        .param("start", startEntry)
        .param("outcome", outcome)
        .param("reason", reason)
        .update();
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", endEntry)
        .param("id", targetId)
        .update();
    return endEntry;
  }

  private UUID seedUser() {
    UUID id = UUID.randomUUID();
    String username = "u" + id.toString().replace("-", "").substring(0, 20);
    jdbc.sql(
            "insert into studio_user(id, username, password_hash, role) values (:id, :name, 'x', 'USER')")
        .param("id", id)
        .param("name", username)
        .update();
    return id;
  }

  private UUID insertEntry(UUID parent, String kind, String payload) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            """
            insert into harness_entry
              (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
            values (:id, :session, :parent, :kind, cast(:payload as jsonb), 0, 0)
            """)
        .param("id", id)
        .param("session", sessionId)
        .param("parent", parent)
        .param("kind", kind)
        .param("payload", payload)
        .update();
    return id;
  }

  private UUID insertThreadEntry(UUID threadId) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            """
            insert into harness_entry
              (id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
            values (:id, :session, :parent, 'TURN_START',
                    jsonb_build_object('ownerThreadId', cast(:thread as text)), 1, 0)
            """)
        .param("id", id)
        .param("session", sessionId)
        .param("parent", rootEntry)
        .param("thread", threadId)
        .update();
    return id;
  }

  private void insertThread(UUID id, UUID head, String name) {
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

  private long mergeCount(UUID space) {
    return jdbc.sql("select count(*) from chat_space_merge where space_id = :space")
        .param("space", space)
        .query(Long.class)
        .single();
  }

  private long occupancyCount(UUID operationId) {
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

  private long workCount(UUID id) {
    return jdbc.sql(
            "select count(*) from durable_work where target_kind = :kind and target_id = :id")
        .param("kind", ChatSpaceMerges.WORK_TYPE)
        .param("id", id)
        .query(Long.class)
        .single();
  }

  private static <T> ObjectProvider<T> provider(Class<T> type, T value) {
    return new ObjectProvider<>() {
      @Override
      public T getObject() {
        return value;
      }

      @Override
      public T getObject(Object... args) {
        return value;
      }
    };
  }
}
