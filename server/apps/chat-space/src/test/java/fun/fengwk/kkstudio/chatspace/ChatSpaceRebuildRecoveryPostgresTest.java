package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Real PostgreSQL concurrency, crash, stale-owner and host-fence tests for rebuild recovery. */
@Testcontainers
class ChatSpaceRebuildRecoveryPostgresTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final Long ACTOR = ChatSpaceTestIds.nextId();
  private static final Long SPACE = ChatSpaceTestIds.nextId();
  private static final Long ENV = ChatSpaceTestIds.nextId();
  private static final Long SESSION = ChatSpaceTestIds.nextId();
  private static final Long THREAD = ChatSpaceTestIds.nextId();
  private static final Long SIBLING = ChatSpaceTestIds.nextId();
  private static final Long ROOT_ENTRY = ChatSpaceTestIds.nextId();
  private static final String CWD = "/managed/recovery";
  private static final String TICKET_TARGET = ChatSpaceRebuildRecovery.WORK_TYPE;

  private DriverManagerDataSource dataSource;
  private JdbcClient jdbc;
  private JdbcTransactionManager txManager;
  private TransactionTemplate transactions;
  private AnnotationConfigApplicationContext context;
  private ChatSpaceThreadOperations threadOperations;
  private ChatSpaceRebuildRecovery recovery;
  private ChatSpaceWorkspaces service;

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final WorkspaceVersions versions = mock(WorkspaceVersions.class);
  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace hostWorkspace = mock(HostWorkspace.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);

  @SuppressWarnings("unchecked")
  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);

  private final HostStamp stamp = new HostStamp(EnvironmentId.of(ENV), UUID.randomUUID());

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
  }

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement(proxyTargetClass = true)
  static class TxConfig {}

  @BeforeEach
  void setUp() {
    dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
    txManager = new JdbcTransactionManager(dataSource);
    transactions = new TransactionTemplate(txManager);

    context = new AnnotationConfigApplicationContext();
    context.register(TxConfig.class);
    context.registerBean(JdbcClient.class, () -> jdbc);
    context.registerBean(JdbcTransactionManager.class, () -> txManager);
    context.registerBean(
        ChatSpaceThreadOperations.class, () -> new ChatSpaceThreadOperations(jdbc));
    context.refresh();
    threadOperations = context.getBean(ChatSpaceThreadOperations.class);

    jdbc.sql("delete from chat_space_thread_operation").update();
    jdbc.sql("delete from durable_work where target_kind = :kind")
        .param("kind", TICKET_TARGET)
        .update();
    seedRows();

    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true);
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(access.lockUse(any(), any(), anyCollection(), eq(false))).thenReturn(List.of());
    when(access.lockUse(any(), any(), anyCollection(), eq(true))).thenReturn(List.of());
    when(relations.lockPlacement(eq(SPACE), any()))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(workspaces.find(SIBLING))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(harness.threadRoots(any()))
        .thenAnswer(
            call -> {
              List<Long> ids = call.getArgument(0);
              Long id = ids.getFirst();
              return List.of(new ThreadRoot(id, id, SESSION, ThreadKind.USER));
            });
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(runtime.isTreeConverged(any())).thenReturn(true);
    when(versions.isPending(any())).thenReturn(false);
    when(runtimes.getObject()).thenReturn(runtime);
    when(hostWorkspace.armRebuild(any())).thenAnswer(call -> UUID.randomUUID());

    recovery =
        new ChatSpaceRebuildRecovery(
            jdbc,
            txManager,
            mock(NotificationBus.class),
            threadOperations,
            workspaces,
            hosts,
            hostWorkspace,
            ChatSpaceTestIds::nextId);
    service = newService();
  }

  @AfterEach
  void tearDown() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  void normalRebuildOccupiesAllPublicRootsOutsideDbTxAndLeavesNoResidue() {
    UUID ticket = UUID.randomUUID();
    when(hostWorkspace.armRebuild(any()))
        .thenAnswer(
            call -> {
              assertFalse(inTx());
              return ticket;
            });
    when(hostWorkspace.rebuild(any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(inTx());
              assertEquals(ticket, call.getArgument(1, UUID.class));
              assertEquals(2L, operationCount());
              assertEquals(1L, workCount());
              Boolean delayed =
                  jdbc.sql(
                          "select available_at > statement_timestamp() + interval '60 seconds'"
                              + " and available_at <= statement_timestamp() + interval '3 minutes'"
                              + " from durable_work where target_kind = :kind")
                      .param("kind", TICKET_TARGET)
                      .query(Boolean.class)
                      .single();
              assertTrue(delayed);
              return "new-baseline";
            });

    ChatSpaceThreadWorkspaceDTO result =
        service.rebuild(ACTOR, SPACE, THREAD, service.preview(ACTOR, SPACE, THREAD).confirmation());
    assertEquals("new-baseline", result.commit());
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());
    verify(hostWorkspace, never()).fenceRebuild(any());
    verify(hostWorkspace, times(1)).rebuild(any(), eq(ticket));
  }

  @Test
  void concurrentSiblingRejectedAndSiblingBusyPendingOrOccupiedBlocksAdmission() throws Exception {
    CountDownLatch inRebuild = new CountDownLatch(1);
    CountDownLatch finishRebuild = new CountDownLatch(1);
    AtomicInteger rebuildCalls = new AtomicInteger();
    when(hostWorkspace.rebuild(any(), any()))
        .thenAnswer(
            call -> {
              rebuildCalls.incrementAndGet();
              inRebuild.countDown();
              assertTrue(finishRebuild.await(10, TimeUnit.SECONDS));
              return "done-sha";
            });

    ExecutorService executor = Executors.newFixedThreadPool(3);
    try {
      Future<ChatSpaceThreadWorkspaceDTO> first =
          executor.submit(
              () ->
                  service.rebuild(
                      ACTOR, SPACE, THREAD, service.preview(ACTOR, SPACE, THREAD).confirmation()));
      assertTrue(inRebuild.await(5, TimeUnit.SECONDS));
      assertEquals(2L, operationCount());
      assertEquals(1L, distinctOperationCount());

      Future<DomainException> siblingFailure =
          executor.submit(
              () ->
                  assertThrows(
                      DomainException.class,
                      () -> service.rebuild(ACTOR, SPACE, SIBLING, UUID.randomUUID())));
      assertEquals(
          ChatSpaceThreadOperations.CONFLICT_REASON,
          siblingFailure.get(5, TimeUnit.SECONDS).reason());
      assertEquals(1, rebuildCalls.get());

      finishRebuild.countDown();
      first.get(5, TimeUnit.SECONDS);
      assertEquals(0L, operationCount());
      assertEquals(0L, workCount());
    } finally {
      finishRebuild.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    when(runtime.isTreeConverged(SIBLING)).thenReturn(false);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class,
                () -> service.rebuild(ACTOR, SPACE, THREAD, UUID.randomUUID()))
            .reason());
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());

    when(runtime.isTreeConverged(SIBLING)).thenReturn(true);
    when(versions.isPending(SIBLING)).thenReturn(true);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class,
                () -> service.rebuild(ACTOR, SPACE, THREAD, UUID.randomUUID()))
            .reason());
    assertEquals(0L, operationCount());

    when(versions.isPending(SIBLING)).thenReturn(false);
    Long mergeOp = ChatSpaceTestIds.nextId();
    threadOperations.acquire(
        ACTOR, SPACE, mergeOp, ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE, List.of(SIBLING));
    assertEquals(
        ChatSpaceThreadOperations.CONFLICT_REASON,
        assertThrows(
                DomainException.class,
                () -> service.rebuild(ACTOR, SPACE, THREAD, UUID.randomUUID()))
            .reason());
    assertEquals(1L, threadOperations.countOwned(mergeOp));
    assertEquals(0L, workCount());
    threadOperations.release(mergeOp);
  }

  @Test
  void crashedOwnerWorkWaitsTwoMinutesThenFencesWithoutRerunningRebuild() {
    Long oldOp = ChatSpaceTestIds.nextId();
    seedCrashedRebuild(oldOp);

    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());
    assertTrue(recovery.claim().isEmpty(), "2-minute delay must not be claimable immediately");

    makeWorkDue();
    WorkClaim claim = recovery.claim().orElseThrow();
    assertFalse(inTx());
    doAnswer(
            call -> {
              assertFalse(inTx());
              assertNotEquals(oldOp, threadOperations.rebuildOperationAt(THREAD));
              return null;
            })
        .when(hostWorkspace)
        .fenceRebuild(any());

    recovery.dispatch(claim);
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());
    verify(hostWorkspace, times(1)).fenceRebuild(any());
    verify(hostWorkspace, never()).rebuild(any(), any());
  }

  @Test
  void lateArmTicketAfterRecoveryCasCannotStartRebuild() throws Exception {
    CountDownLatch armEntered = new CountDownLatch(1);
    CountDownLatch releaseArm = new CountDownLatch(1);
    when(hostWorkspace.armRebuild(any()))
        .thenAnswer(
            call -> {
              armEntered.countDown();
              assertTrue(releaseArm.await(10, TimeUnit.SECONDS));
              return UUID.randomUUID();
            });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<ChatSpaceThreadWorkspaceDTO> lateRequest =
          executor.submit(
              () ->
                  service.rebuild(
                      ACTOR, SPACE, THREAD, service.preview(ACTOR, SPACE, THREAD).confirmation()));
      assertTrue(armEntered.await(5, TimeUnit.SECONDS));
      assertEquals(2L, operationCount());

      makeWorkDue();
      recovery.dispatch(recovery.claim().orElseThrow());
      assertEquals(0L, operationCount());
      assertEquals(0L, workCount());

      releaseArm.countDown();
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> lateRequest.get(5, TimeUnit.SECONDS));
      assertEquals(
          ChatSpaceThreadOperations.CONFLICT_REASON,
          ((DomainException) failure.getCause()).reason());
      assertEquals(0L, operationCount());
      assertEquals(0L, workCount());
      verify(hostWorkspace, never()).rebuild(any(), any());
      verify(hostWorkspace, times(1)).fenceRebuild(any());
    } finally {
      releaseArm.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void barrierFailureRetainsReassignedRowsAndReschedulesAndOldOwnerCannotReleaseThem() {
    Long oldOp = ChatSpaceTestIds.nextId();
    seedCrashedRebuild(oldOp);
    makeWorkDue();
    WorkClaim claim = recovery.claim().orElseThrow();

    doThrow(
            DomainException.unavailable(
                HostWorkspace.WORKSPACE_UNAVAILABLE, "session barrier failed"))
        .when(hostWorkspace)
        .fenceRebuild(any());
    recovery.dispatch(claim);

    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());
    assertNull(
        jdbc.sql("select lease_token from durable_work where target_kind = :k")
            .param("k", TICKET_TARGET)
            .query(UUID.class)
            .optional()
            .orElse(null));
    assertEquals(0L, threadOperations.countOwned(oldOp));

    // Old owner release is a no-op on the reassigned generation and keeps the Work row.
    recovery.releaseOwned(THREAD, oldOp);
    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());

    makeWorkDue();
    doNothing().when(hostWorkspace).fenceRebuild(any());
    recovery.dispatch(recovery.claim().orElseThrow());
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());
    verify(hostWorkspace, never()).rebuild(any(), any());
  }

  @Test
  void directoryMissingWithOccupancyKeepsRowsAndReschedulesWork() {
    Long oldOp = ChatSpaceTestIds.nextId();
    seedCrashedRebuild(oldOp);
    makeWorkDue();
    WorkClaim claim = recovery.claim().orElseThrow();
    when(workspaces.find(THREAD)).thenReturn(Optional.empty());

    recovery.dispatch(claim);

    assertEquals(2L, operationCount());
    assertEquals(2L, threadOperations.countOwned(oldOp));
    assertEquals(1L, workCount());
    UUID lease =
        jdbc.sql("select lease_token from durable_work where target_kind = :k")
            .param("k", TICKET_TARGET)
            .query(UUID.class)
            .optional()
            .orElse(null);
    assertNull(lease, "Work must be rescheduled (lease cleared), not completed or kept leased");
    verify(hostWorkspace, never()).fenceRebuild(any());
  }

  @Test
  void databaseFailureDuringRecoveryPropagatesWithoutRescheduleOrRelease() {
    Long oldOp = ChatSpaceTestIds.nextId();
    seedCrashedRebuild(oldOp);
    makeWorkDue();
    WorkClaim claim = recovery.claim().orElseThrow();
    when(workspaces.find(THREAD))
        .thenThrow(new DataRetrievalFailureException("simulated db read failure"));

    assertThrows(DataRetrievalFailureException.class, () -> recovery.dispatch(claim));

    assertEquals(2L, operationCount());
    assertEquals(2L, threadOperations.countOwned(oldOp));
    assertEquals(1L, workCount());
    UUID lease =
        jdbc.sql("select lease_token from durable_work where target_kind = :k")
            .param("k", TICKET_TARGET)
            .query(UUID.class)
            .optional()
            .orElse(null);
    assertEquals(
        claim.leaseToken(), lease, "DB error must not release or reschedule the Work lease");
    verify(hostWorkspace, never()).fenceRebuild(any());
  }

  @Test
  void expiredClaimAndWrongOperationIdCannotReleaseRowsOrWork() {
    Long oldOp = ChatSpaceTestIds.nextId();
    seedCrashedRebuild(oldOp);
    makeWorkDue();
    WorkClaim claim = recovery.claim().orElseThrow();
    jdbc.sql(
            "update durable_work set lease_until = statement_timestamp() - interval '1 second' where target_kind = :k")
        .param("k", TICKET_TARGET)
        .update();

    recovery.dispatch(claim);
    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());
    verify(hostWorkspace, never()).fenceRebuild(any());

    Long newerOp = ChatSpaceTestIds.nextId();
    threadOperations.reassign(oldOp, newerOp);
    recovery.releaseOwned(THREAD, oldOp);
    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());
  }

  @Test
  void rebuildTimeoutOnlyReleasesWhenImmediateFenceSucceedsOtherwiseWorkerFencesLater() {
    when(hostWorkspace.rebuild(any(), any()))
        .thenThrow(DomainException.unavailable(HostWorkspace.WORKSPACE_UNAVAILABLE, "rpc timeout"));
    doThrow(new IllegalStateException("offline")).when(hostWorkspace).fenceRebuild(any());

    UUID confirmation = service.preview(ACTOR, SPACE, THREAD).confirmation();
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    assertEquals(2L, operationCount());
    assertEquals(1L, workCount());

    doNothing().when(hostWorkspace).fenceRebuild(any());
    makeWorkDue();
    recovery.dispatch(recovery.claim().orElseThrow());
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    verify(hostWorkspace, times(1)).armRebuild(any());
    verify(hostWorkspace, times(1)).rebuild(any(), any());

    // Only a new preview allows a new attempt. A successful fence releases even on timeout.
    UUID fresh = service.preview(ACTOR, SPACE, THREAD).confirmation();
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, fresh))
            .reason());
    verify(hostWorkspace, times(2)).rebuild(any(), any());
    assertEquals(0L, operationCount());
    assertEquals(0L, workCount());
  }

  private void seedCrashedRebuild(Long operationId) {
    transactions.executeWithoutResult(
        status -> {
          recovery.register(THREAD);
          threadOperations.acquire(
              ACTOR,
              SPACE,
              operationId,
              ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
              List.of(THREAD, SIBLING));
        });
  }

  private void makeWorkDue() {
    jdbc.sql(
            "update durable_work set available_at = statement_timestamp() - interval '1 second' where target_kind = :k")
        .param("k", TICKET_TARGET)
        .update();
  }

  private ChatSpaceWorkspaces newService() {
    return new ChatSpaceWorkspaces(
        access,
        workspaces,
        versions,
        hosts,
        hostWorkspace,
        harness,
        threadOperations,
        new ThreadOperationAdmission(jdbc, threadOperations),
        transactions,
        runtimes,
        relations,
        recovery,
        new ChatSpaceRebuildConfirmations(jdbc, new WorkspaceMergeRuntimeQuery(jdbc)),
        ChatSpaceTestIds::nextId);
  }

  private static boolean inTx() {
    return TransactionSynchronizationManager.isActualTransactionActive();
  }

  private long operationCount() {
    return jdbc.sql("select count(*) from chat_space_thread_operation").query(Long.class).single();
  }

  private long distinctOperationCount() {
    return jdbc.sql("select count(distinct operation_id) from chat_space_thread_operation")
        .query(Long.class)
        .single();
  }

  private long workCount() {
    return jdbc.sql("select count(*) from durable_work where target_kind = :k")
        .param("k", TICKET_TARGET)
        .query(Long.class)
        .single();
  }

  private void seedRows() {
    jdbc.sql("delete from harness_thread where session_id = :s").param("s", SESSION).update();
    jdbc.sql("delete from harness_entry where session_id = :s").param("s", SESSION).update();
    jdbc.sql("delete from harness_session where id = :s").param("s", SESSION).update();
    jdbc.sql("delete from chat_space_member where space_id=:s").param("s", SPACE).update();
    jdbc.sql("delete from chat_space where id = :s").param("s", SPACE).update();
    jdbc.sql("delete from studio_user where id = :u").param("u", ACTOR).update();
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values (:id,:name,'x','USER')")
        .param("id", ACTOR)
        .param("name", "u" + ACTOR.toString().substring(0, 12))
        .update();
    jdbc.sql("insert into chat_space(id,title) values (:id,'Recovery')")
        .param("id", SPACE)
        .update();
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values (:s,:a,'OWNER')")
        .param("s", SPACE)
        .param("a", ACTOR)
        .update();
    jdbc.sql("insert into harness_session(id,title) values (:id,'Recovery')")
        .param("id", SESSION)
        .update();
    jdbc.sql(
            "insert into harness_entry(id,session_id,kind,payload,path_turn_count,path_tool_call_count) values (:id,:s,'ROOT','{}'::jsonb,0,0)")
        .param("id", ROOT_ENTRY)
        .param("s", SESSION)
        .update();
    seedThread(THREAD, "root-a");
    seedThread(SIBLING, "root-b");
  }

  private void seedThread(Long id, String name) {
    jdbc.sql(
            """
        insert into harness_thread
          (id,session_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version)
        values (:id,:s,:head,:hash,:name,:id,'USER','RUNNABLE',1,0)
        """)
        .param("id", id)
        .param("s", SESSION)
        .param("head", ROOT_ENTRY)
        .param("hash", "a".repeat(64))
        .param("name", name)
        .update();
  }
}
