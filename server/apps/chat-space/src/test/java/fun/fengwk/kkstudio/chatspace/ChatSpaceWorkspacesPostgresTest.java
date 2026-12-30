package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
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

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Testcontainers
class ChatSpaceWorkspacesPostgresTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final Long ACTOR = ChatSpaceTestIds.nextId();
  private static final Long SPACE = ChatSpaceTestIds.nextId();
  private static final Long ENV = ChatSpaceTestIds.nextId();
  private static final Long SESSION = ChatSpaceTestIds.nextId();
  private static final Long THREAD = ChatSpaceTestIds.nextId();
  private static final Long THREAD_B = ChatSpaceTestIds.nextId();
  private static final Long ROOT_ENTRY = ChatSpaceTestIds.nextId();
  private static final String CWD = "/managed/thread";

  private AnnotationConfigApplicationContext context;
  private DriverManagerDataSource dataSource;
  private JdbcClient jdbc;
  private JdbcTransactionManager txManager;
  private TransactionTemplate transactions;
  private ChatSpaceThreadOperations threadOperations;
  private ChatSpaceRebuildRecovery recovery;

  private final SpaceRelations relations = mock(SpaceRelations.class);

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final WorkspaceVersions versions = mock(WorkspaceVersions.class);
  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace hostWorkspace = mock(HostWorkspace.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);

  @SuppressWarnings("unchecked")
  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);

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
    JdbcTransactionManager txManager = new JdbcTransactionManager(dataSource);
    this.txManager = txManager;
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
        .param("kind", ChatSpaceRebuildRecovery.WORK_TYPE)
        .update();
    seedPlacementRows();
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

    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true);
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(access.lockUse(any(), any(), anyCollection(), ArgumentMatchers.eq(false)))
        .thenReturn(List.of());
    when(access.lockUse(any(), any(), anyCollection(), ArgumentMatchers.eq(true)))
        .thenReturn(List.of());
    when(relations.lockPlacement(ArgumentMatchers.eq(SPACE), any()))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(List.of(new ThreadRoot(THREAD, THREAD, SESSION, ThreadKind.USER)));
    HostStamp stamp = new HostStamp(EnvironmentId.of(ENV), UUID.randomUUID());
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(runtime.isTreeConverged(any())).thenReturn(true);
    when(hostWorkspace.armRebuild(any())).thenReturn(UUID.randomUUID());
    when(runtimes.getObject()).thenReturn(runtime);
  }

  @AfterEach
  void tearDown() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  void confirmationExpiresOnDatabaseClockAndBindsScopeAcrossNodes() {
    var issuer = newService();
    var consumer = newService();
    UUID token = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
    when(workspaces.find(THREAD_B))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(harness.threadRoots(List.of(THREAD_B)))
        .thenReturn(List.of(new ThreadRoot(THREAD_B, THREAD_B, SESSION, ThreadKind.USER)));
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD_B, token))
            .reason());
    Long other = ChatSpaceTestIds.nextId();
    when(relations.membership(SPACE, other)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    when(access.visiblePlacement(other, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(access.canUseEnv(other, ENV, SPACE)).thenReturn(true);
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(other, SPACE, THREAD, token))
            .reason());
    assertTrue(
        jdbc.sql(
                "select expires_at between clock_timestamp()+interval '4 minutes' and clock_timestamp()+interval '5 minutes' from chat_space_rebuild_confirmation where token=:token")
            .param("token", token)
            .query(Boolean.class)
            .single());
    when(hostWorkspace.inspect(any()))
        .thenReturn(new Status(CWD, null, "WORKTREE_GIT_FILE_MISSING"));
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.MEMBER));
    assertEquals(
        "OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    assertEquals(
        1,
        jdbc.sql(
                "update chat_space_rebuild_confirmation set expires_at=clock_timestamp() where token=:token")
            .param("token", token)
            .update());
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    UUID fresh = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
    seedThread(ChatSpaceTestIds.nextId(), "new-branch");
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, fresh))
            .reason());
    verify(hostWorkspace, times(0)).armRebuild(any());
    assertEquals(0L, operationCount());
  }

  @Test
  void ownerRevokedAfterArmCannotReachHostAndTokenRemainsSpent() {
    UUID token = newService().preview(ACTOR, SPACE, THREAD).confirmation();
    when(hostWorkspace.armRebuild(any()))
        .thenAnswer(
            call -> {
              when(relations.membership(SPACE, ACTOR))
                  .thenReturn(Optional.of(SpaceRelations.Role.MEMBER));
              return UUID.randomUUID();
            });
    assertEquals(
        "OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> newService().rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> newService().rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    verify(hostWorkspace, times(0)).rebuild(any(), any());
    assertEquals(0L, operationCount());
  }

  @Test
  void concurrentRebuildIsExcludedByPersistentOccupancyWithoutHoldingDbLocksDuringIo()
      throws Exception {
    UUID token = newService().preview(ACTOR, SPACE, THREAD).confirmation();
    CountDownLatch enteredHostIo = new CountDownLatch(1);
    CountDownLatch releaseHostIo = new CountDownLatch(1);
    AtomicInteger rebuildCalls = new AtomicInteger();
    when(hostWorkspace.rebuild(any(), any()))
        .thenAnswer(
            call -> {
              rebuildCalls.incrementAndGet();
              enteredHostIo.countDown();
              assertTrue(releaseHostIo.await(5, TimeUnit.SECONDS));
              return "rebuilt-commit";
            });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ChatSpaceThreadWorkspaceDTO> first =
          executor.submit(() -> newService().rebuild(ACTOR, SPACE, THREAD, token));
      assertTrue(enteredHostIo.await(5, TimeUnit.SECONDS));
      assertEquals(2L, operationCount());

      assertThrows(
          DuplicateKeyException.class,
          () ->
              jdbc.sql(
                      """
                      insert into chat_space_thread_operation
                        (thread_id, operation_id, space_id, kind, actor_user_id)
                      values (:t, :o, :s, 'WORKSPACE_REBUILD', :a)
                      """)
                  .param("t", THREAD)
                  .param("o", ChatSpaceTestIds.nextId())
                  .param("s", SPACE)
                  .param("a", ACTOR)
                  .update());

      Future<DomainException> secondFailure =
          executor.submit(
              () ->
                  assertThrows(
                      DomainException.class,
                      () -> newService().rebuild(ACTOR, SPACE, THREAD, token)));
      DomainException busy = secondFailure.get(3, TimeUnit.SECONDS);
      assertEquals(ChatSpaceThreadOperations.CONFLICT_REASON, busy.reason());
      assertEquals(1, rebuildCalls.get());

      releaseHostIo.countDown();
      ChatSpaceThreadWorkspaceDTO rebuilt = first.get(5, TimeUnit.SECONDS);
      assertEquals("rebuilt-commit", rebuilt.commit());
      assertEquals(0L, operationCount());

      assertEquals(
          "WORKSPACE_CONFIRMATION_REQUIRED",
          assertThrows(
                  DomainException.class, () -> newService().rebuild(ACTOR, SPACE, THREAD, token))
              .reason());
      when(hostWorkspace.rebuild(any(), any()))
          .thenReturn("again-sha")
          .thenThrow(new IllegalStateException("simulated daemon crash"));
      assertEquals(
          "again-sha",
          newService()
              .rebuild(
                  ACTOR, SPACE, THREAD, newService().preview(ACTOR, SPACE, THREAD).confirmation())
              .commit());
      assertEquals(0L, operationCount());
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(
                  DomainException.class,
                  () ->
                      newService()
                          .rebuild(
                              ACTOR,
                              SPACE,
                              THREAD,
                              newService().preview(ACTOR, SPACE, THREAD).confirmation()))
              .reason());
      assertEquals(0L, operationCount());
      verify(hostWorkspace, times(3)).rebuild(any(), any());
    } finally {
      releaseHostIo.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void threadOperationsAcquireInNumericOrderRollbackConflictsAndReleaseByOperationId() {
    assertDoesNotThrow(() -> threadOperations.requireFree(THREAD));
    Long mergeOperation = ChatSpaceTestIds.nextId();
    // WORKSPACE_MERGE is accepted and occupies both threads (inserted in numeric order internally).
    threadOperations.acquire(
        ACTOR,
        SPACE,
        mergeOperation,
        ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE,
        List.of(THREAD_B, THREAD));
    assertEquals(2L, operationCount());
    assertThrows(DomainException.class, () -> threadOperations.requireFree(THREAD));

    // Rebuild occupancy on an already merge-occupied Thread conflicts and leaves prior rows intact.
    assertThrows(
        DomainException.class,
        () ->
            threadOperations.acquire(
                ACTOR,
                SPACE,
                ChatSpaceTestIds.nextId(),
                ChatSpaceThreadOperations.KIND_WORKSPACE_REBUILD,
                List.of(THREAD)));
    assertEquals(2L, operationCount());

    // A two-target acquisition with one occupied target must roll back its other new row
    // atomically.
    Long freeThread = ChatSpaceTestIds.nextId();
    seedThread(freeThread, "branch-free");
    Long conflictingOperation = ChatSpaceTestIds.nextId();
    assertThrows(
        DomainException.class,
        () ->
            threadOperations.acquire(
                ACTOR,
                SPACE,
                conflictingOperation,
                ChatSpaceThreadOperations.KIND_WORKSPACE_MERGE,
                List.of(THREAD, freeThread)));
    assertEquals(2L, operationCount());
    assertDoesNotThrow(() -> threadOperations.requireFree(freeThread));

    threadOperations.release(conflictingOperation);
    assertEquals(2L, operationCount());
    threadOperations.release(mergeOperation);
    threadOperations.release(mergeOperation);
    assertEquals(0L, operationCount());
    assertDoesNotThrow(() -> threadOperations.requireFree(THREAD_B));
  }

  private long operationCount() {
    return jdbc.sql("select count(*) from chat_space_thread_operation").query(Long.class).single();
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

  private void seedPlacementRows() {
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
    jdbc.sql("insert into chat_space(id,title) values (:id,'Workspace')")
        .param("id", SPACE)
        .update();
    jdbc.sql("insert into chat_space_member(space_id,user_id,role) values (:s,:a,'OWNER')")
        .param("s", SPACE)
        .param("a", ACTOR)
        .update();
    jdbc.sql("insert into harness_session(id,title) values (:id,'Workspace')")
        .param("id", SESSION)
        .update();
    jdbc.sql(
            """
            insert into harness_entry(id,session_id,kind,payload,path_turn_count,path_tool_call_count)
            values (:id,:s,'ROOT','{}'::jsonb,0,0)
            """)
        .param("id", ROOT_ENTRY)
        .param("s", SESSION)
        .update();
    seedThread(THREAD, "main");
    seedThread(THREAD_B, "branch-b");
  }

  private void seedThread(Long threadId, String name) {
    jdbc.sql(
            """
            insert into harness_thread
              (id,session_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version)
            values
              (:id,:s,:head,:hash,:name,:id,'USER','RUNNABLE',1,0)
            """)
        .param("id", threadId)
        .param("s", SESSION)
        .param("head", ROOT_ENTRY)
        .param("hash", "a".repeat(64))
        .param("name", name)
        .update();
  }
}
