package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TaskBudget;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;

import java.time.Instant;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

class ChatSpaceWorkspacesTest {
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID ENV = UUID.randomUUID();
  private static final UUID SESSION = UUID.randomUUID();
  private static final UUID THREAD = UUID.randomUUID();
  private static final String CWD = "/work/managed";

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final WorkspaceVersions versions = mock(WorkspaceVersions.class);
  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace hostWorkspace = mock(HostWorkspace.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final JdbcClient jdbc = mock(JdbcClient.class);
  private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  @SuppressWarnings("unchecked")
  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final AtomicBoolean inDatabaseTx = new AtomicBoolean();

  private final TransactionTemplate transactions =
      new TransactionTemplate(
          new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
              inDatabaseTx.set(true);
              return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
              inDatabaseTx.set(false);
            }

            @Override
            public void rollback(TransactionStatus status) {
              inDatabaseTx.set(false);
            }
          });

  private final ChatSpaceWorkspaces service =
      new ChatSpaceWorkspaces(
          access, workspaces, versions, hosts, hostWorkspace, harness, jdbc, transactions, runtimes);
  private final HostStamp stamp = new HostStamp(EnvironmentId.of(ENV), UUID.randomUUID());
  private final UUID executionId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true);
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(List.of(new ThreadRoot(THREAD, THREAD, SESSION, ThreadKind.USER)));
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(runtimes.getObject()).thenReturn(runtime);
    when(jdbc.sql(anyString())).thenReturn(statement);
    when(statement.param(anyString(), ArgumentMatchers.<Object>any())).thenReturn(statement);
    when(statement.update()).thenReturn(1);
    when(access.lockUse(any(), any(), anyCollection(), ArgumentMatchers.eq(false)))
        .thenReturn(List.of());
  }

  @Test
  void capabilityNeverProbesHostWithoutSpaceEnvironmentGrant() {
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(false);
    DomainException failure =
        assertThrows(
            DomainException.class, () -> service.capability(ACTOR, SPACE, ENV));
    assertEquals(DomainErrorCode.NOT_FOUND, failure.code());
    verifyNoInteractions(hosts, hostWorkspace);

    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true);
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.empty());
    assertFalse(service.capability(ACTOR, SPACE, ENV).available());
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    assertTrue(service.capability(ACTOR, SPACE, ENV).available());
    when(hostWorkspace.available(stamp)).thenReturn(false);
    assertFalse(service.capability(ACTOR, SPACE, ENV).available());
  }

  @Test
  void nonPublicRootsCrossSpaceAndRevokedGrantsAreIndistinguishableNotFound() {
    when(workspaces.find(THREAD))
        .thenReturn(
            Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    // Cross-space placement is 404.
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(UUID.randomUUID(), ENV, CWD)));
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));

    // Subagent or non-root thread is 404 even if ThreadWorkspaces returns a row.
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(
            List.of(new ThreadRoot(THREAD, UUID.randomUUID(), SESSION, ThreadKind.SUBAGENT)));
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));
    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, UUID.randomUUID()));

    // Revoked environment grant is 404.
    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(List.of(new ThreadRoot(THREAD, THREAD, SESSION, ThreadKind.USER)));
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(false);
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));
  }

  @Test
  void statusReportsExistingOfflineAndManagedStatesWithoutFakingCommits() {
    when(workspaces.find(THREAD))
        .thenReturn(
            Optional.of(new Directory(SESSION, ENV, WorkspaceMode.EXISTING, "/shared")));
    ChatSpaceThreadWorkspaceDTO existing = service.workspace(ACTOR, SPACE, THREAD);
    assertEquals(WorkspaceMode.EXISTING, existing.mode());
    assertEquals("/shared", existing.cwd());
    assertNull(existing.commit());
    assertEquals(ChatSpaceWorkspaces.EXISTING_UNMANAGED, existing.unavailableReason());
    verify(hostWorkspace, never()).inspect(any());

    when(workspaces.find(THREAD))
        .thenReturn(
            Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.empty());
    ChatSpaceThreadWorkspaceDTO offline = service.workspace(ACTOR, SPACE, THREAD);
    assertNull(offline.commit());
    assertEquals(ChatSpaceWorkspaces.HOST_OFFLINE, offline.unavailableReason());

    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.inspect(any()))
        .thenReturn(new Status(CWD, "commit-1", null));
    ChatSpaceThreadWorkspaceDTO healthy = service.workspace(ACTOR, SPACE, THREAD);
    assertEquals("commit-1", healthy.commit());
    assertNull(healthy.unavailableReason());
  }

  @Test
  void checkpointRequiresTurnEndOnCanonicalPathAndReturnsExplicitUnavailable() {
    UUID onPathEnd = UUID.randomUUID();
    UUID onPathMessage = UUID.randomUUID();
    UUID otherBranchEnd = UUID.randomUUID();
    stubPath(entry(onPathEnd, true), entry(onPathMessage, false));
    when(versions.findCommit(SESSION, onPathEnd)).thenReturn(Optional.of("sha-1"));
    when(versions.findCommit(SESSION, otherBranchEnd)).thenReturn(Optional.of("sha-other"));

    ChatSpaceWorkspaceCheckpointDTO found =
        service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd);
    assertEquals("sha-1", found.commit());
    assertNull(found.unavailableReason());

    // Never returns an unrecorded commit hash for an unknown checkpoint.
    when(versions.findCommit(SESSION, onPathEnd)).thenReturn(Optional.empty());
    ChatSpaceWorkspaceCheckpointDTO missing =
        service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd);
    assertNull(missing.commit());
    assertEquals(ChatSpaceWorkspaces.COMMIT_UNAVAILABLE, missing.unavailableReason());

    // Other-branch entry and non-TURN_END on-path entry are both 404 before version lookup.
    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, otherBranchEnd));
    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, onPathMessage));
    verify(versions, never()).findCommit(SESSION, otherBranchEnd);
    verify(versions, never()).findCommit(SESSION, onPathMessage);
  }

  @Test
  void rebuildRefusesExistingHealthyOrBusyTargetsBeforeTouchingGit() {
    when(workspaces.find(THREAD))
        .thenReturn(
            Optional.of(new Directory(SESSION, ENV, WorkspaceMode.EXISTING, "/shared")));
    assertEquals(
        "WORKSPACE_REBUILD_NOT_MANAGED",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD))
            .reason());

    when(workspaces.find(THREAD))
        .thenReturn(
            Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, "sha-1", null));
    assertEquals(
        "WORKSPACE_NOT_INVALIDATED",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD))
            .reason());

    when(hostWorkspace.inspect(any()))
        .thenReturn(new Status(CWD, null, "GIT_METADATA_MISSING"));
    when(runtime.isTreeConverged(THREAD)).thenReturn(false);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD))
            .reason());
    verify(hostWorkspace, never()).rebuild(any());
  }

  @Test
  void rebuildRunsHostIoOutsideDatabaseTransactionsAndReleasesOccupancy() {
    AtomicBoolean insideHostIo = new AtomicBoolean();
    when(hostWorkspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertFalse(inDatabaseTx.get());
              return new Status(CWD, null, "GIT_METADATA_MISSING");
            });
    when(runtime.isTreeConverged(THREAD)).thenReturn(true);
    when(hostWorkspace.rebuild(any()))
        .thenAnswer(
            call -> {
              assertFalse(inDatabaseTx.get());
              insideHostIo.set(true);
              return "new-baseline-sha";
            });

    ChatSpaceThreadWorkspaceDTO result = service.rebuild(ACTOR, SPACE, THREAD);
    assertTrue(insideHostIo.get());
    assertEquals("new-baseline-sha", result.commit());
    assertNull(result.unavailableReason());
    assertFalse(inDatabaseTx.get());
    verify(jdbc).sql(ArgumentMatchers.contains("insert into chat_space_thread_operation"));
    verify(jdbc).sql(ArgumentMatchers.contains("delete from chat_space_thread_operation"));
  }

  @Test
  void rebuildRejectsConcurrentOccupancyAndReleasesAfterHostFailure() {
    when(hostWorkspace.inspect(any()))
        .thenReturn(new Status(CWD, null, "GIT_METADATA_MISSING"));
    when(runtime.isTreeConverged(THREAD)).thenReturn(true);
    when(statement.update()).thenThrow(new DuplicateKeyException("pk"));
    DomainException busy =
        assertThrows(DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD));
    assertEquals("WORKSPACE_OPERATION_CONFLICT", busy.reason());
    verify(hostWorkspace, never()).rebuild(any());

    doReturn(1).when(statement).update();
    when(hostWorkspace.rebuild(any()))
        .thenThrow(new IllegalStateException("host failed mid-operation"));
    DomainException failed =
        assertThrows(DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD));
    assertEquals(DomainErrorCode.UNAVAILABLE, failed.code());
    verify(jdbc, times(1)).sql(ArgumentMatchers.contains("delete from chat_space_thread_operation"));
  }

  @Test
  void executionScopeAllowsOnlyAuthorizedAtMostOneLayerDelegation() {
    Execution execution =
        new Execution(
            UUID.randomUUID(), ACTOR, SESSION, THREAD, SPACE, ENV, CWD);
    assertFalse(service.validExecutionScope(execution, null));
    assertFalse(service.validExecutionScope(execution, executionId));

    UUID rootAgent = UUID.randomUUID();
    UUID childAgent = UUID.randomUUID();
    ActiveSpec active = active(executionId, rootAgent, childAgent, List.of());
    when(runtimes.getObject()).thenReturn(runtime);
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(active.execution));
    when(access.revoked(active.turn)).thenReturn(false);
    assertTrue(service.validExecutionScope(execution, executionId));

    ActiveSpec oneLayer = active(executionId, rootAgent, childAgent, List.of(rootAgent));
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(oneLayer.execution));
    assertTrue(service.validExecutionScope(execution, executionId));

    ActiveSpec twoLayers =
        active(executionId, rootAgent, childAgent, List.of(rootAgent, UUID.randomUUID()));
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(twoLayers.execution));
    assertFalse(service.validExecutionScope(execution, executionId));

    ActiveSpec crossSpaceTurn = activeInSpace(executionId, UUID.randomUUID(), List.of());
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(crossSpaceTurn.execution));
    assertFalse(service.validExecutionScope(execution, executionId));

    ActiveSpec revoked = active(executionId, rootAgent, childAgent, List.of(rootAgent));
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(revoked.execution));
    when(access.revoked(revoked.turn)).thenReturn(true);
    assertFalse(service.validExecutionScope(execution, executionId));
  }

  private record ActiveSpec(ActiveExecution execution, TurnIdentity turn) {}

  private static ActiveSpec active(
      UUID executionId, UUID rootAgent, UUID agent, List<UUID> path) {
    var turn =
        new TurnIdentity(
            executionId,
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(agent, ACTOR, "builtin"),
            null,
            path,
            UUID.randomUUID(),
            1L);
    return new ActiveSpec(
        new ActiveExecution(turn, SESSION, THREAD, EnvironmentId.of(ENV)), turn);
  }

  private static ActiveSpec activeInSpace(
      UUID executionId, UUID space, List<UUID> path) {
    var turn =
        new TurnIdentity(
            executionId,
            ACTOR,
            space,
            new TurnIdentity.AgentRef(UUID.randomUUID(), ACTOR, "builtin"),
            null,
            path,
            UUID.randomUUID(),
            1L);
    return new ActiveSpec(
        new ActiveExecution(turn, SESSION, THREAD, EnvironmentId.of(ENV)), turn);
  }

  private void stubPath(Entry... entries) {
    ThreadHistory history = mock(ThreadHistory.class);
    ThreadState thread = mock(ThreadState.class);
    EntryPath path = mock(EntryPath.class);
    when(thread.sessionId()).thenReturn(SESSION);
    when(history.thread()).thenReturn(thread);
    when(history.path()).thenReturn(path);
    when(path.entries()).thenReturn(List.of(entries));
    when(runtime.getThreadHistory(THREAD)).thenReturn(history);
  }

  private static Entry entry(UUID id, boolean turnEnd) {
    EntryPayload payload =
        turnEnd
            ? new TurnEndPayload(
                UUID.randomUUID(), TurnEndOutcome.COMPLETED, false, null, null)
            : new NotificationPayload(
                UUID.randomUUID(),
                NotificationKind.TASK_BUDGET,
                UUID.randomUUID(),
                null,
                new TaskBudget(1, 10));
    return new Entry(id, SESSION, UUID.randomUUID(), payload, Instant.now());
  }

  private static void assertNotFound(Runnable call) {
    DomainException failure = assertThrows(DomainException.class, call::run);
    assertEquals(DomainErrorCode.NOT_FOUND, failure.code());
  }
}
