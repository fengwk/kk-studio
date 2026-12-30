package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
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
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlWorkspaceVersions;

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
  private static final Long OTHER_OWNER = ChatSpaceTestIds.nextId();
  private static final Long SPACE = ChatSpaceTestIds.nextId();
  private static final Long GROUP = ChatSpaceTestIds.nextId();
  private static final Long ENV = ChatSpaceTestIds.nextId();
  private static final Long SESSION = ChatSpaceTestIds.nextId();
  private static final Long THREAD = ChatSpaceTestIds.nextId();
  private static final Long THREAD_B = ChatSpaceTestIds.nextId();
  private static final Long ROOT_ENTRY = ChatSpaceTestIds.nextId();
  private static final String INVALIDATED = "THREAD_BRANCH_MISSING";

  private AnnotationConfigApplicationContext nodeA;
  private AnnotationConfigApplicationContext nodeB;
  private JdbcClient jdbc;
  private ChatSpaceThreadOperations threadOperations;
  private ChatSpaceWorkspaces issuer;
  private ChatSpaceWorkspaces consumer;

  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace hostWorkspace = mock(HostWorkspace.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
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
    nodeA = newNode();
    nodeB = newNode();
    jdbc = nodeA.getBean(JdbcClient.class);
    threadOperations = nodeA.getBean(ChatSpaceThreadOperations.class);
    issuer = nodeA.getBean(ChatSpaceWorkspaces.class);
    consumer = nodeB.getBean(ChatSpaceWorkspaces.class);

    jdbc.sql("delete from chat_space_thread_operation").update();
    jdbc.sql("delete from durable_work where target_kind = :kind")
        .param("kind", ChatSpaceRebuildRecovery.WORK_TYPE)
        .update();
    seedPlacementRows();
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.inspect(any()))
        .thenAnswer(
            call ->
                new Status(cwd(call.getArgument(0, Target.class).threadId()), null, INVALIDATED));
    when(runtime.isTreeConverged(any())).thenReturn(true);
    when(hostWorkspace.armRebuild(any())).thenAnswer(call -> UUID.randomUUID());
  }

  @AfterEach
  void tearDown() {
    if (nodeA != null) {
      nodeA.close();
    }
    if (nodeB != null) {
      nodeB.close();
    }
  }

  @Test
  void executionLostAfterArmingIsRecheckedInFreshSnapshotBeforeRebuild() {
    Long agent = ChatSpaceTestIds.nextId();
    Long executionId = ChatSpaceTestIds.nextId();
    var execution =
        new Execution(
            ChatSpaceTestIds.nextId(),
            OTHER_OWNER,
            SESSION,
            SESSION,
            THREAD,
            SPACE,
            ENV,
            cwd(THREAD),
            agent);
    var token = issuer.preview(OTHER_OWNER, SPACE, THREAD).confirmation();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values (:id,:owner,'local-agent','local',:env,'claude')")
        .param("id", agent)
        .param("owner", OTHER_OWNER)
        .param("env", ENV)
        .update();
    try {
      var turn =
          new TurnIdentity(
              execution.controlId(),
              OTHER_OWNER,
              SPACE,
              new TurnIdentity.AgentRef(agent, OTHER_OWNER, "local"),
              new TurnIdentity.Placement(ENV, OTHER_OWNER, cwd(THREAD)),
              List.of(),
              jdbc.sql("select last_value from studio_authorization_epoch")
                  .query(Long.class)
                  .single());
      var active = new ActiveExecution(turn, SESSION, THREAD, EnvironmentId.of(ENV));
      when(runtime.findActiveExecution(executionId))
          .thenAnswer(
              call -> {
                assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                assertEquals(
                    "repeatable read",
                    jdbc.sql("show transaction_isolation").query(String.class).single());
                return Optional.of(active);
              });
      when(hostWorkspace.armRebuild(any()))
          .thenAnswer(
              call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                jdbc.sql("update agent set deleted_at = current_timestamp where id = :id")
                    .param("id", agent)
                    .update();
                return UUID.randomUUID();
              });
      var service = new ExecutionWorkspaces(issuer, mock(ChatSpaceMerges.class));
      var failure =
          assertThrows(
              DomainException.class, () -> service.rebuild(execution, executionId, THREAD, token));
      assertEquals("EXECUTION_FORBIDDEN", failure.reason());
      verify(runtime, times(3)).findActiveExecution(executionId);
      verify(hostWorkspace).armRebuild(any());
      verify(hostWorkspace, never()).rebuild(any(), any());
      assertEquals(0, operationCount());
    } finally {
      jdbc.sql("delete from agent where id = :id").param("id", agent).update();
    }
  }

  @Test
  void confirmationExpiresOnDatabaseClockAndBindsScopeAcrossNodes() {
    var preview = issuer.preview(ACTOR, SPACE, THREAD);
    UUID token = preview.confirmation();
    assertEquals(List.of(THREAD, THREAD_B), preview.threads());
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD_B, token))
            .reason());
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(
                DomainException.class, () -> consumer.rebuild(OTHER_OWNER, SPACE, THREAD, token))
            .reason());
    assertTrue(
        jdbc.sql(
                "select expires_at between clock_timestamp()+interval '4 minutes' and clock_timestamp()+interval '5 minutes' from chat_space_rebuild_confirmation where token=:token")
            .param("token", token)
            .query(Boolean.class)
            .single());
    var target = new Target(stamp, SESSION, THREAD);
    when(hostWorkspace.inspect(target))
        .thenReturn(new Status(cwd(THREAD), null, "WORKTREE_GIT_FILE_MISSING"));
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    when(hostWorkspace.inspect(target)).thenReturn(new Status(cwd(THREAD), null, INVALIDATED));
    setActorRole("MEMBER");
    assertEquals(
        "OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    setActorRole("OWNER");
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
    moveSiblingHead();
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, fresh))
            .reason());
    UUID current = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
    seedThread(ChatSpaceTestIds.nextId(), "new-branch");
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, current))
            .reason());
    verify(hostWorkspace, never()).armRebuild(any());
    verify(hostWorkspace, never()).rebuild(any(), any());
    assertEquals(0L, operationCount());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void revocationAfterArmCannotReachHostAndTokenRemainsSpent(boolean revokeEnvironmentShare) {
    UUID token = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
    when(hostWorkspace.armRebuild(any()))
        .thenAnswer(
            call -> {
              if (revokeEnvironmentShare) {
                assertEquals(
                    1,
                    jdbc.sql(
                            "delete from chat_space_environment where space_id = :s and environment_id = :e")
                        .param("s", SPACE)
                        .param("e", ENV)
                        .update());
              } else {
                setActorRole("MEMBER");
              }
              return UUID.randomUUID();
            });
    assertEquals(
        revokeEnvironmentShare ? "RESOURCE_NOT_FOUND" : "OWNER_REQUIRED",
        assertThrows(DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    if (revokeEnvironmentShare) {
      shareEnvironment();
    } else {
      setActorRole("OWNER");
    }
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(DomainException.class, () -> issuer.rebuild(ACTOR, SPACE, THREAD, token))
            .reason());
    verify(hostWorkspace).armRebuild(any());
    verify(hostWorkspace, never()).rebuild(any(), any());
    assertEquals(0L, operationCount());
  }

  @Test
  void concurrentRebuildIsExcludedByPersistentOccupancyWithoutHoldingDbLocksDuringIo()
      throws Exception {
    UUID token = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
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
          executor.submit(() -> consumer.rebuild(ACTOR, SPACE, THREAD, token));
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
                      DomainException.class, () -> issuer.rebuild(ACTOR, SPACE, THREAD, token)));
      DomainException busy = secondFailure.get(3, TimeUnit.SECONDS);
      assertEquals(ChatSpaceThreadOperations.CONFLICT_REASON, busy.reason());
      assertEquals(1, rebuildCalls.get());

      releaseHostIo.countDown();
      ChatSpaceThreadWorkspaceDTO rebuilt = first.get(5, TimeUnit.SECONDS);
      assertEquals("rebuilt-commit", rebuilt.commit());
      assertEquals(0L, operationCount());

      assertEquals(
          "WORKSPACE_CONFIRMATION_REQUIRED",
          assertThrows(DomainException.class, () -> issuer.rebuild(ACTOR, SPACE, THREAD, token))
              .reason());
      verify(hostWorkspace).armRebuild(any());
      verify(hostWorkspace).rebuild(any(), any());

      doReturn("again-sha")
          .doThrow(new IllegalStateException("simulated daemon crash"))
          .when(hostWorkspace)
          .rebuild(any(), any());
      assertEquals(
          "again-sha",
          consumer
              .rebuild(ACTOR, SPACE, THREAD, issuer.preview(ACTOR, SPACE, THREAD).confirmation())
              .commit());
      assertEquals(0L, operationCount());
      UUID failedToken = issuer.preview(ACTOR, SPACE, THREAD).confirmation();
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(
                  DomainException.class, () -> consumer.rebuild(ACTOR, SPACE, THREAD, failedToken))
              .reason());
      assertEquals(0L, operationCount());
      assertEquals(
          "WORKSPACE_CONFIRMATION_REQUIRED",
          assertThrows(
                  DomainException.class, () -> issuer.rebuild(ACTOR, SPACE, THREAD, failedToken))
              .reason());
      verify(hostWorkspace, times(3)).armRebuild(any());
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

  private AnnotationConfigApplicationContext newNode() {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    var context = new AnnotationConfigApplicationContext();
    context.register(
        TxConfig.class,
        ChatSpaceJdbcRelations.class,
        StudioUserLock.class,
        EnvironmentAccessQuery.class,
        AgentAccessQuery.class,
        SpaceAccess.class,
        HarnessPlacementQuery.class,
        ChatSpaceThreadWorkspaces.class,
        ChatSpaceThreadOperations.class,
        ThreadOperationAdmission.class,
        PostgresqlWorkspaceVersions.class,
        WorkspaceMergeRuntimeQuery.class,
        ChatSpaceRebuildRecovery.class,
        ChatSpaceRebuildConfirmations.class,
        ChatSpaceWorkspaces.class);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(
        JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
    context.registerBean(
        TransactionTemplate.class,
        () -> new TransactionTemplate(context.getBean(JdbcTransactionManager.class)));
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.registerBean(IdGenerator.class, () -> ChatSpaceTestIds::nextId);
    context.registerBean(EnvironmentHostQueries.class, () -> hosts);
    context.registerBean(HostWorkspace.class, () -> hostWorkspace);
    context.registerBean(HarnessRuntime.class, () -> runtime);
    context.refresh();
    return context;
  }

  private void setActorRole(String role) {
    assertEquals(
        1,
        jdbc.sql("update chat_space_member set role = :role where space_id = :s and user_id = :a")
            .param("role", role)
            .param("s", SPACE)
            .param("a", ACTOR)
            .update());
  }

  private void moveSiblingHead() {
    Long turnStart = ChatSpaceTestIds.nextId();
    Long newHead = ChatSpaceTestIds.nextId();
    jdbc.sql(
            """
            insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count)
            values (:start,:s,:root,'TURN_START','{"reason":"INPUT"}'::jsonb,1,0),
                   (:end,:s,:start,'TURN_END',jsonb_build_object('turnStartEntryId',cast(:start as text),'outcome','COMPLETED'),1,0)
            """)
        .param("start", turnStart)
        .param("end", newHead)
        .param("s", SESSION)
        .param("root", ROOT_ENTRY)
        .update();
    jdbc.sql("update harness_thread set head_entry_id = :head where id = :id")
        .param("head", newHead)
        .param("id", THREAD_B)
        .update();
  }

  private void seedPlacementRows() {
    jdbc.sql("delete from harness_thread where session_id = :s").param("s", SESSION).update();
    jdbc.sql("delete from chat_space_session where session_id = :s").param("s", SESSION).update();
    jdbc.sql("delete from harness_entry where session_id = :s").param("s", SESSION).update();
    jdbc.sql("delete from harness_session where id = :s").param("s", SESSION).update();
    jdbc.sql("delete from chat_space_member where space_id=:s").param("s", SPACE).update();
    jdbc.sql("delete from chat_space_group where id = :g").param("g", GROUP).update();
    jdbc.sql("delete from chat_space where id = :s").param("s", SPACE).update();
    jdbc.sql("delete from environment where id = :e").param("e", ENV).update();
    jdbc.sql("delete from studio_user where id in (:users)")
        .param("users", List.of(ACTOR, OTHER_OWNER))
        .update();

    for (Long user : List.of(ACTOR, OTHER_OWNER)) {
      jdbc.sql(
              "insert into studio_user(id,username,password_hash,role) values (:id,:name,'x','USER')")
          .param("id", user)
          .param("name", "u" + user)
          .update();
    }
    jdbc.sql("insert into chat_space(id,title) values (:id,'Workspace')")
        .param("id", SPACE)
        .update();
    jdbc.sql(
            "insert into chat_space_member(space_id,user_id,role) values (:s,:a,'OWNER'),(:s,:b,'OWNER')")
        .param("s", SPACE)
        .param("a", ACTOR)
        .param("b", OTHER_OWNER)
        .update();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values (:e,:owner,'test-host','{}')")
        .param("e", ENV)
        .param("owner", OTHER_OWNER)
        .update();
    shareEnvironment();
    jdbc.sql("insert into chat_space_group(id,space_id,kind,name) values (:g,:s,'ROOT','root')")
        .param("g", GROUP)
        .param("s", SPACE)
        .update();
    jdbc.sql("insert into harness_session(id,title) values (:id,'Workspace')")
        .param("id", SESSION)
        .update();
    jdbc.sql(
            """
            insert into chat_space_session
              (space_id,group_id,position,session_id,created_by_user_id,environment_id,workspace_mode)
            values (:s,:g,0,:session,:a,:e,'MANAGED')
            """)
        .param("s", SPACE)
        .param("g", GROUP)
        .param("session", SESSION)
        .param("a", ACTOR)
        .param("e", ENV)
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

  private void shareEnvironment() {
    jdbc.sql(
            "insert into chat_space_environment(space_id,environment_id,shared_by_user_id) values (:s,:e,:owner)")
        .param("s", SPACE)
        .param("e", ENV)
        .param("owner", OTHER_OWNER)
        .update();
  }

  private static String cwd(Long threadId) {
    return "/managed/thread-" + threadId;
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
    jdbc.sql(
            "insert into chat_space_thread_workspace(session_id,thread_id,cwd,initial_commit) values (:s,:t,:cwd,:commit)")
        .param("s", SESSION)
        .param("t", threadId)
        .param("cwd", cwd(threadId))
        .param("commit", "b".repeat(40))
        .update();
  }
}
