package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Status;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceWorkspaceCheckpointDTO;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

class ChatSpaceWorkspacesTest {
  private static final Long ACTOR = ChatSpaceTestIds.nextId();
  private static final Long SPACE = ChatSpaceTestIds.nextId();
  private static final Long ENV = ChatSpaceTestIds.nextId();
  private static final Long SESSION = ChatSpaceTestIds.nextId();
  private static final Long THREAD = ChatSpaceTestIds.nextId();
  private static final String CWD = "/work/managed";

  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final WorkspaceVersions versions = mock(WorkspaceVersions.class);
  private final EnvironmentHostQueries hosts = mock(EnvironmentHostQueries.class);
  private final HostWorkspace hostWorkspace = mock(HostWorkspace.class);
  private final HarnessPlacementQuery harness = mock(HarnessPlacementQuery.class);
  private final ChatSpaceThreadOperations threadOperations = mock(ChatSpaceThreadOperations.class);
  private final ThreadOperationAdmission admission = mock(ThreadOperationAdmission.class);
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private final ChatSpaceRebuildRecovery rebuildRecovery = mock(ChatSpaceRebuildRecovery.class);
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

  private final ChatSpaceRebuildConfirmations confirmations =
      mock(ChatSpaceRebuildConfirmations.class);
  private final UUID confirmation = UUID.randomUUID();
  private final ChatSpaceWorkspaces service =
      new ChatSpaceWorkspaces(
          access,
          workspaces,
          versions,
          hosts,
          hostWorkspace,
          harness,
          threadOperations,
          admission,
          transactions,
          runtimes,
          relations,
          rebuildRecovery,
          confirmations,
          ChatSpaceTestIds::nextId);
  private final HostStamp stamp = new HostStamp(EnvironmentId.of(ENV), UUID.randomUUID());
  private final Long executionId = ChatSpaceTestIds.nextId();

  @BeforeEach
  void setUp() {
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    when(access.isMember(ACTOR, SPACE)).thenReturn(true);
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
    when(access.lockUse(any(), any(), anyCollection(), ArgumentMatchers.eq(false)))
        .thenReturn(List.of());
    when(access.lockUse(any(), any(), anyCollection(), ArgumentMatchers.eq(true)))
        .thenReturn(List.of());
    when(relations.lockPlacement(SPACE, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(admission.requireFreeSession(SESSION)).thenReturn(List.of(THREAD));
    when(threadOperations.countOwned(any())).thenReturn(1L);
    when(runtime.isTreeConverged(any())).thenReturn(true);
    when(hostWorkspace.armRebuild(any())).thenReturn(UUID.randomUUID());
  }

  @Test
  void compareCapturesRunningTargetOutsideLocksAndFencesSourceAndReplay() {
    Long source = ChatSpaceTestIds.nextId();
    Long head = ChatSpaceTestIds.nextId();
    Long targetHead = ChatSpaceTestIds.nextId();
    var execution =
        new Execution(executionId, ACTOR, SESSION, SESSION, THREAD, SPACE, ENV, CWD, null);
    var input =
        new ExecutionRequest(
            execution,
            executionId,
            List.of(source.toString(), "--head", head.toString()),
            "inv",
            null,
            () -> true);
    when(runtime.findActiveExecution(executionId))
        .thenReturn(Optional.of(activeInSpace(executionId, SPACE).execution()));
    when(workspaces.find(source))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, "/source")));
    when(harness.threadRoots(List.of(source)))
        .thenReturn(List.of(new ThreadRoot(source, source, SESSION, ThreadKind.USER)));
    var from = mock(ThreadState.class);
    var to = mock(ThreadState.class);
    when(runtime.findThreadState(source)).thenReturn(Optional.of(from));
    when(runtime.findThreadState(THREAD)).thenReturn(Optional.of(to));
    when(to.headEntryId()).thenReturn(targetHead);
    when(runtime.isTreeConverged(THREAD)).thenReturn(false);
    var materials = mock(WorkspaceMergeMaterials.class);
    var keys = new ArrayList<UUID>();
    when(hostWorkspace.captureReadOnly(any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(inDatabaseTx.get());
              HostWorkspace.Target target = call.getArgument(0);
              keys.add(call.getArgument(1));
              return target.threadId().equals(source) ? "a".repeat(40) : "b".repeat(40);
            });
    var json = new ObjectMapper();
    var operation = new WorkspaceCompareOperation(service, hostWorkspace, materials, json);
    assertEquals("workspace.compare", operation.name());
    var compare = new WorkspaceOperationArgs.Compare(source, head);
    assertEquals(
        "TURN_HEAD_CHANGED",
        assertThrows(DomainException.class, () -> service.comparisonCut(input, compare)).reason());
    when(from.headEntryId()).thenReturn(head);
    when(versions.isPending(source)).thenReturn(true);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(DomainException.class, () -> service.comparisonCut(input, compare)).reason());
    when(versions.isPending(source)).thenReturn(false);
    when(runtime.isTreeConverged(source)).thenReturn(false);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(DomainException.class, () -> service.comparisonCut(input, compare)).reason());
    when(runtime.isTreeConverged(source)).thenReturn(true);
    when(materials.prepare(
            execution.tempTarget(),
            stamp,
            source,
            head,
            "a".repeat(40),
            THREAD,
            targetHead,
            "b".repeat(40)))
        .thenReturn(new WorkspaceMergeMaterials.Prepared("/temp/manifest.json", null));
    for (int i = 0; i < 2; i++) {
      var result = operation.execute(input);
      assertEquals(
          "/temp/manifest.json",
          json.readTree(result.getResultJson()).path("manifestPath").asString());
    }
    assertEquals(4, keys.size());
    assertFalse(keys.get(0).equals(keys.get(1)));
    assertEquals(keys.subList(0, 2), keys.subList(2, 4));
    verify(hostWorkspace, never()).snapshot(any(), any());
    verify(threadOperations, never()).acquire(any(), any(), any(), any(), any());
    var delegated =
        active(executionId, ChatSpaceTestIds.nextId(), List.of(ChatSpaceTestIds.nextId()));
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(delegated.execution()));
    assertEquals(
        "EXECUTION_FORBIDDEN",
        assertThrows(DomainException.class, () -> service.comparisonCut(input, compare)).reason());
    when(runtime.findActiveExecution(executionId))
        .thenReturn(Optional.of(activeInSpace(executionId, SPACE).execution()));
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true, true, false);
    operation.execute(input);
    assertEquals(6, keys.size());
    verify(materials, times(2)).prepare(any(), any(), any(), any(), any(), any(), any(), any());
    operation.execute(input);
    assertEquals(6, keys.size());
  }

  @Test
  void capabilityChecksMembershipAndEnvironmentGrantBeforeAndAfterHostProbe() {
    when(access.isMember(ACTOR, SPACE)).thenReturn(false);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> service.capability(ACTOR, SPACE, ENV)).code());
    verifyNoInteractions(hosts, hostWorkspace);

    when(access.isMember(ACTOR, SPACE)).thenReturn(true);
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(false);
    assertThrows(DomainException.class, () -> service.capability(ACTOR, SPACE, ENV));
    verifyNoInteractions(hosts);

    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(true);
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.empty());
    assertFalse(service.capability(ACTOR, SPACE, ENV).available());
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    assertTrue(service.capability(ACTOR, SPACE, ENV).available());

    // Membership revoked during the slow probe must hide the result.
    when(access.isMember(ACTOR, SPACE)).thenReturn(true, false);
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> service.capability(ACTOR, SPACE, ENV)).code());
  }

  @Test
  void nonPublicRootsCrossSpaceAndRevokedGrantsAreIndistinguishableNotFound() {
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(ChatSpaceTestIds.nextId(), ENV, CWD)));
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));

    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)));
    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(
            List.of(
                new ThreadRoot(THREAD, ChatSpaceTestIds.nextId(), SESSION, ThreadKind.SUBAGENT)));
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));
    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, ChatSpaceTestIds.nextId()));

    when(harness.threadRoots(List.of(THREAD)))
        .thenReturn(List.of(new ThreadRoot(THREAD, THREAD, SESSION, ThreadKind.USER)));
    when(access.canUseEnv(ACTOR, ENV, SPACE)).thenReturn(false);
    assertNotFound(() -> service.workspace(ACTOR, SPACE, THREAD));
  }

  @Test
  void statusReportsExistingOfflineGitUnavailableAndManagedStatesHonestly() {
    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.EXISTING, "/shared")));
    ChatSpaceThreadWorkspaceDTO existing = service.workspace(ACTOR, SPACE, THREAD);
    assertEquals(WorkspaceMode.EXISTING, existing.mode());
    assertNull(existing.commit());
    assertFalse(existing.rebuildable());
    assertEquals(WorkspaceVersions.REASON_EXISTING_WORKSPACE, existing.unavailableReason());
    verify(hostWorkspace, never()).inspect(any());

    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.empty());
    assertEquals(
        ChatSpaceWorkspaces.HOST_OFFLINE,
        service.workspace(ACTOR, SPACE, THREAD).unavailableReason());

    when(hosts.ready(EnvironmentId.of(ENV))).thenReturn(Optional.of(stamp));
    when(hostWorkspace.available(stamp)).thenReturn(false);
    assertEquals(
        HostWorkspace.WORKSPACE_GIT_UNAVAILABLE,
        service.workspace(ACTOR, SPACE, THREAD).unavailableReason());

    when(hostWorkspace.available(stamp)).thenReturn(true);
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, "commit-1", null));
    ChatSpaceThreadWorkspaceDTO healthy = service.workspace(ACTOR, SPACE, THREAD);
    assertEquals("commit-1", healthy.commit());
    assertFalse(healthy.rebuildable());
    when(hostWorkspace.inspect(any()))
        .thenReturn(new Status(CWD, null, "WORKTREE_GIT_FILE_MISSING"));
    assertTrue(service.workspace(ACTOR, SPACE, THREAD).rebuildable());
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.MEMBER));
    assertFalse(service.workspace(ACTOR, SPACE, THREAD).rebuildable());
    when(relations.membership(SPACE, ACTOR)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "REPOSITORY_UNAVAILABLE"));
    assertFalse(service.workspace(ACTOR, SPACE, THREAD).rebuildable());
    assertNull(healthy.unavailableReason());
  }

  @Test
  void slowWorkspaceInspectRechecksAccessBeforeReturningStatus() {
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, "commit-1", null));
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, CWD)), Optional.empty());
    assertEquals(
        DomainErrorCode.NOT_FOUND,
        assertThrows(DomainException.class, () -> service.workspace(ACTOR, SPACE, THREAD)).code());
  }

  @Test
  void checkpointReadsOneSnapshotAndReportsMissingPendingOrUnrecorded() {
    Long onPathEnd = ChatSpaceTestIds.nextId();
    Long onPathNote = ChatSpaceTestIds.nextId();
    Long otherBranchEnd = ChatSpaceTestIds.nextId();
    stubPath(entry(onPathEnd, true), entry(onPathNote, false));
    when(versions.findSnapshot(SESSION, onPathEnd))
        .thenReturn(Optional.of(new WorkspaceVersions.Snapshot("sha-1", null)))
        .thenReturn(
            Optional.of(
                new WorkspaceVersions.Snapshot(null, WorkspaceVersions.REASON_SNAPSHOT_FAILED)))
        .thenReturn(Optional.of(new WorkspaceVersions.Snapshot(null, null)))
        .thenReturn(Optional.empty());

    ChatSpaceWorkspaceCheckpointDTO found = service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd);
    assertEquals("sha-1", found.commit());
    assertNull(found.unavailableReason());
    verify(versions, never()).findMissingReason(any(), any());

    ChatSpaceWorkspaceCheckpointDTO specific = service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd);
    assertNull(specific.commit());
    assertEquals(WorkspaceVersions.REASON_SNAPSHOT_FAILED, specific.unavailableReason());

    ChatSpaceWorkspaceCheckpointDTO pending = service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd);
    assertNull(pending.commit());
    assertEquals(ChatSpaceWorkspaces.COMMIT_UNAVAILABLE, pending.unavailableReason());

    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, otherBranchEnd));
    assertNotFound(() -> service.checkpoint(ACTOR, SPACE, THREAD, onPathNote));
    verify(versions, never()).findSnapshot(SESSION, otherBranchEnd);
    assertEquals(pending, service.checkpoint(ACTOR, SPACE, THREAD, onPathEnd));
  }

  @Test
  void invalidatedWhitelistExcludesNullUnexplainedTimeoutAndGitUnavailable() {
    List<Status> nonInvalidated =
        List.of(
            new Status(CWD, null, null),
            new Status(CWD, "", null),
            new Status(CWD, null, HostWorkspace.WORKSPACE_GIT_UNAVAILABLE),
            new Status(CWD, null, "REPOSITORY_UNAVAILABLE"),
            new Status(CWD, null, "WORKTREE_OWNERSHIP_UNVERIFIED"),
            new Status(CWD, null, HostWorkspace.WORKSPACE_UNAVAILABLE),
            new Status(CWD, null, "HOST_PREPARATION_UNAVAILABLE"),
            new Status(CWD, "still-healthy-commit", null),
            new Status(CWD, "still-healthy-commit", "THREAD_BRANCH_MISSING"));
    for (Status status : nonInvalidated) {
      when(hostWorkspace.inspect(any())).thenReturn(status);
      assertEquals(
          "WORKSPACE_NOT_INVALIDATED",
          assertThrows(
                  DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
              .reason());
    }
    when(hostWorkspace.inspect(any())).thenReturn(null);
    assertEquals(
        "WORKSPACE_NOT_INVALIDATED",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    verify(hostWorkspace, never()).rebuild(any(), any());
    verifyNoInteractions(threadOperations);
  }

  @Test
  void rebuildRefusesExistingOrBusyTargetsAndPropagatesHostTimeoutWithoutRebuilding() {
    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.EXISTING, "/shared")));
    assertEquals(
        "WORKSPACE_REBUILD_NOT_MANAGED",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());

    when(workspaces.find(THREAD))
        .thenReturn(Optional.of(new Directory(SESSION, ENV, WorkspaceMode.MANAGED, CWD)));
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(runtime.isTreeConverged(THREAD)).thenReturn(false);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());

    // Timeout while inspecting is propagated and never interpreted as permission to rebuild.
    when(runtime.isTreeConverged(THREAD)).thenReturn(true);
    DomainException timeout =
        DomainException.unavailable("HOST_PREPARATION_UNAVAILABLE", "host timed out");
    when(hostWorkspace.inspect(any())).thenThrow(timeout);
    assertEquals(
        "HOST_PREPARATION_UNAVAILABLE",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    verify(hostWorkspace, never()).rebuild(any(), any());
    verifyNoInteractions(threadOperations);
  }

  @Test
  void rebuildRunsHostIoOutsideDatabaseTransactionsAndReleasesOccupancy() {
    AtomicBoolean insideHostIo = new AtomicBoolean();
    when(hostWorkspace.inspect(any()))
        .thenAnswer(
            call -> {
              assertFalse(inDatabaseTx.get());
              return new Status(CWD, null, "WORKTREE_GIT_FILE_MISSING");
            });
    when(runtime.isTreeConverged(THREAD)).thenReturn(true);
    when(hostWorkspace.rebuild(any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(inDatabaseTx.get());
              insideHostIo.set(true);
              return "new-baseline-sha";
            });

    ChatSpaceThreadWorkspaceDTO result = service.rebuild(ACTOR, SPACE, THREAD, confirmation);
    assertTrue(insideHostIo.get());
    assertEquals("new-baseline-sha", result.commit());
    assertFalse(result.rebuildable());
    assertNull(result.unavailableReason());
    assertFalse(inDatabaseTx.get());
    verify(rebuildRecovery).register(THREAD);
    verify(rebuildRecovery).releaseOwned(ArgumentMatchers.eq(THREAD), any(Long.class));
  }

  @Test
  void rebuildFailureOnlyReleasesAfterSuccessfulHostFence() {
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(hostWorkspace.rebuild(any(), any()))
        .thenThrow(new IllegalStateException("host failed mid-operation"));

    doThrow(new IllegalStateException("host offline")).when(hostWorkspace).fenceRebuild(any());
    DomainException failed =
        assertThrows(
            DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation));
    assertEquals(HostWorkspace.WORKSPACE_UNAVAILABLE, failed.reason());
    verify(rebuildRecovery, never()).releaseOwned(any(), any());

    doNothing().when(hostWorkspace).fenceRebuild(any());
    clearInvocations(rebuildRecovery);
    assertThrows(DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation));
    verify(rebuildRecovery).releaseOwned(ArgumentMatchers.eq(THREAD), any(Long.class));
  }

  @Test
  void preRebuildArmFailureReleasesWithoutFenceOrRebuild() {
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(hostWorkspace.armRebuild(any())).thenThrow(new IllegalStateException("arm timeout"));
    assertThrows(DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation));
    verify(rebuildRecovery).releaseOwned(ArgumentMatchers.eq(THREAD), any(Long.class));
    verify(hostWorkspace, never()).fenceRebuild(any());
    verify(hostWorkspace, never()).rebuild(any(), any());
  }

  @Test
  void successfulRebuildReleaseFailureIsNotRetriedOrFenced() {
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(hostWorkspace.rebuild(any(), any())).thenReturn("ok-sha");
    doThrow(new IllegalStateException("db release failed"))
        .when(rebuildRecovery)
        .releaseOwned(ArgumentMatchers.eq(THREAD), any(Long.class));

    assertThrows(
        IllegalStateException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation));
    verify(rebuildRecovery, times(1)).releaseOwned(ArgumentMatchers.eq(THREAD), any(Long.class));
    verify(hostWorkspace, never()).fenceRebuild(any());
  }

  @Test
  void siblingBusyOrPendingCheckpointRejectsWholeSessionBeforeOccupancy() {
    Long sibling = ChatSpaceTestIds.nextId();
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    when(admission.requireFreeSession(SESSION)).thenReturn(List.of(THREAD, sibling));
    when(versions.isPending(sibling)).thenReturn(true);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    verify(rebuildRecovery, never()).register(any());
    verify(threadOperations, never()).acquire(any(), any(), any(), any(), any());

    when(versions.isPending(sibling)).thenReturn(false);
    when(runtime.isTreeConverged(sibling)).thenReturn(false);
    assertEquals(
        "WORKSPACE_THREAD_BUSY",
        assertThrows(
                DomainException.class, () -> service.rebuild(ACTOR, SPACE, THREAD, confirmation))
            .reason());
    verify(rebuildRecovery, never()).register(any());
  }

  @Test
  void cliConfirmationBindsAllRootsAndIsSpentBeforeUnknownHostResult() {
    var json = new ObjectMapper();
    var operation = new WorkspaceRebuildOperation(new ExecutionWorkspaces(service), json);
    var execution =
        new Execution(executionId, ACTOR, SESSION, SESSION, THREAD, SPACE, ENV, CWD, null);
    var active = activeInSpace(executionId, SPACE);
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(active.execution()));
    when(hostWorkspace.inspect(any())).thenReturn(new Status(CWD, null, "THREAD_BRANCH_MISSING"));
    var expected =
        new ChatSpaceWorkspaces.RebuildScope(
            ACTOR,
            SPACE,
            new ChatSpaceWorkspaces.Resolved(THREAD, SESSION, ENV, WorkspaceMode.MANAGED, CWD),
            stamp,
            "THREAD_BRANCH_MISSING",
            List.of(THREAD));
    when(confirmations.issue(expected)).thenReturn(confirmation);
    AtomicBoolean spent = new AtomicBoolean();
    doAnswer(
            call -> {
              if (!expected.equals(call.getArgument(0))
                  || !confirmation.equals(call.getArgument(1))
                  || spent.getAndSet(true)) {
                throw DomainException.conflict("WORKSPACE_CONFIRMATION_REQUIRED", "Invalid token");
              }
              return null;
            })
        .when(confirmations)
        .consume(any(), any());
    var preview =
        operation.execute(
            new ExecutionRequest(
                execution, executionId, List.of(THREAD.toString()), "preview", null, () -> true));
    String token = json.readTree(preview.getResultJson()).get("confirmation").asString();
    var args = List.of(THREAD.toString(), "--confirmation", token);
    verify(hostWorkspace, never()).armRebuild(any());
    when(admission.requireFreeSession(SESSION))
        .thenReturn(List.of(THREAD, ChatSpaceTestIds.nextId()));
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(
                DomainException.class,
                () ->
                    operation.execute(
                        new ExecutionRequest(
                            execution, executionId, args, "changed", null, () -> true)))
            .reason());
    verify(rebuildRecovery, never()).register(any());
    when(admission.requireFreeSession(SESSION)).thenReturn(List.of(THREAD));
    when(hostWorkspace.rebuild(any(), any())).thenThrow(new IllegalStateException("unknown"));
    var failure =
        assertThrows(
            DomainException.class,
            () ->
                operation.execute(
                    new ExecutionRequest(execution, executionId, args, "first", null, () -> true)));
    var result = json.readTree(ExecutionOperations.businessFailure(failure, args).getResultJson());
    assertEquals("WORKSPACE_UNAVAILABLE", result.path("code").asString());
    assertEquals("UNKNOWN", result.path("outcome").asString());
    assertEquals(
        "WORKSPACE_CONFIRMATION_REQUIRED",
        assertThrows(
                DomainException.class,
                () ->
                    operation.execute(
                        new ExecutionRequest(
                            execution, executionId, args, "retry", null, () -> true)))
            .reason());
    verify(hostWorkspace).rebuild(any(), any());
    verify(hostWorkspace).fenceRebuild(any());
  }

  @Test
  void executionScopeAllowsInternalSubagentsAndChecksRevocations() {
    Execution execution =
        new Execution(
            ChatSpaceTestIds.nextId(), ACTOR, SESSION, SESSION, THREAD, SPACE, ENV, CWD, null);
    assertFalse(service.validExecutionScope(execution, null));
    assertFalse(service.validExecutionScope(execution, executionId));

    Long rootAgent = ChatSpaceTestIds.nextId();
    Long childAgent = ChatSpaceTestIds.nextId();
    ActiveSpec twoLayers =
        active(execution.controlId(), childAgent, List.of(rootAgent, ChatSpaceTestIds.nextId()));
    when(runtime.findActiveExecution(executionId)).thenReturn(Optional.of(twoLayers.execution));
    when(access.revoked(twoLayers.turn)).thenReturn(false);
    assertTrue(service.validExecutionScope(execution, executionId));

    when(access.revoked(twoLayers.turn)).thenReturn(true);
    assertFalse(service.validExecutionScope(execution, executionId));

    when(access.revoked(twoLayers.turn)).thenReturn(false);
    when(runtime.findActiveExecution(executionId))
        .thenReturn(Optional.of(activeInSpace(ChatSpaceTestIds.nextId(), SPACE).execution()));
    assertFalse(service.validExecutionScope(execution, executionId));
    ActiveSpec crossSpaceTurn = activeInSpace(execution.controlId(), ChatSpaceTestIds.nextId());
    when(runtime.findActiveExecution(executionId))
        .thenReturn(Optional.of(crossSpaceTurn.execution));
    assertFalse(service.validExecutionScope(execution, executionId));
  }

  private record ActiveSpec(ActiveExecution execution, TurnIdentity turn) {}

  private static ActiveSpec active(Long controlId, Long agent, List<Long> path) {
    var turn =
        new TurnIdentity(
            controlId,
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(agent, ACTOR, "builtin"),
            null,
            path,
            1L);
    return new ActiveSpec(new ActiveExecution(turn, SESSION, THREAD, EnvironmentId.of(ENV)), turn);
  }

  private static ActiveSpec activeInSpace(Long controlId, Long space) {
    var turn =
        new TurnIdentity(
            controlId,
            ACTOR,
            space,
            new TurnIdentity.AgentRef(ChatSpaceTestIds.nextId(), ACTOR, "builtin"),
            null,
            List.of(),
            1L);
    return new ActiveSpec(new ActiveExecution(turn, SESSION, THREAD, EnvironmentId.of(ENV)), turn);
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

  private static Entry entry(Long id, boolean turnEnd) {
    EntryPayload payload =
        turnEnd
            ? new TurnEndPayload(ChatSpaceTestIds.nextId(), TurnEndOutcome.COMPLETED, false, null)
            : new NotificationPayload(
                UUID.randomUUID(),
                NotificationKind.JOB_WAIT_REMINDER,
                ChatSpaceTestIds.nextId(),
                null,
                new JobWaitReminder(
                    1, List.of(new JobWaitReminder.Item("1", JobKind.SHELL, 10, "Job"))));
    return new Entry(id, SESSION, ChatSpaceTestIds.nextId(), payload, Instant.now());
  }

  private static void assertNotFound(Runnable call) {
    DomainException failure = assertThrows(DomainException.class, call::run);
    assertEquals(DomainErrorCode.NOT_FOUND, failure.code());
  }
}
