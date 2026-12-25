package fun.fengwk.kkstudio.canvas.infra.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasResource;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.infra.postgresql.ClaimedRun;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.prompt.PluginPromptTaskService;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery.Selection;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/** 真实 PostgreSQL 验证撤销事务收敛、提示幂等性以及不确定提交时 OUTPUT pin 的保留。 */
@Import(CanvasFunctionRuntimeTestSupport.FoundationConfiguration.class)
class CanvasFunctionRevocationTransactionTest extends CanvasFunctionRuntimeTestSupport {

  @Autowired private CanvasFunctionWorker worker;

  @Test
  void workerStopsPreDisableRunWithoutEventAndDelayedEventLeavesReplacementAlone() {
    runtimeTransactions =
        transactionsFor(catalogSource.source(), chatSpaceAccess(new AtomicBoolean(true)));
    UUID canvasId = addDocument();
    UUID nodeId = addFunctionNode(canvasId, "before recovery", configWithoutReferences());
    ClaimedRun claim = claimStartedRun(canvasId, nodeId, REQUEST_1, UUID.randomUUID());
    assertEquals(0L, claim.run().authorizationEpoch());
    assertNull(
        jdbc.queryForObject(
            "select pg_sequence_last_value('studio_authorization_epoch')", Long.class));

    disableAndRestore(ACTOR_USER_ID);
    CanvasFunctionStartResult replay = startRun(canvasId, nodeId, REQUEST_1);
    assertFalse(replay.created());
    assertEquals(0L, replay.run().authorizationEpoch());
    assertThrows(
        CanvasFunctionInternalCancellation.class,
        () ->
            transactions.execute(
                tx -> runtimeTransactions.beginSubmit(decode(claim.run()), claim.leaseToken())));
    worker.run(claim);
    assertEquals(CanvasFunctionRunStatus.FAILED, currentRun(nodeId).status());
    assertEquals(
        "Function Run actor no longer has access to this Canvas", currentRun(nodeId).error());
    assertFalse(hasCanvasWork(nodeId));

    ClaimedRun freshClaim = claimStartedRun(canvasId, nodeId, REQUEST_2, UUID.randomUUID());
    assertEquals(1L, freshClaim.run().authorizationEpoch());
    CanvasFunctionRun replacement = currentRun(nodeId);
    assertEquals(1L, replacement.authorizationEpoch());
    deliverAccountEvent(ACTOR_USER_ID, Set.of());
    assertEquals(replacement, currentRun(nodeId));
    assertTrue(hasCanvasWork(nodeId));
    CanvasFunctionFrozenRun submitting =
        transactions.execute(
            tx ->
                runtimeTransactions.beginSubmit(decode(freshClaim.run()), freshClaim.leaseToken()));
    assertEquals(CanvasFunctionSubmitState.SUBMITTING, submitting.submitState());
  }

  @Test
  void delayedEventStopsOnlyPreDisableDirectAndDerivedRuns() {
    runtimeTransactions =
        transactionsFor(catalogSource.source(), chatSpaceAccess(new AtomicBoolean(true)));
    UUID canvasId = addDocument();
    UUID owner = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, ?, ?)",
        owner,
        "prompt-owner",
        "test-only",
        "USER");
    UUID oldNode = addFunctionNode(canvasId, "old prompt", configWithoutReferences());
    UUID newNode = addFunctionNode(canvasId, "new prompt", configWithoutReferences());
    CanvasFunctionRun oldRun = startRun(canvasId, oldNode, REQUEST_1).run();
    disableAndRestore(owner);
    startRun(canvasId, newNode, REQUEST_2);
    CanvasFunctionRun newRun = currentRun(newNode);
    assertEquals(
        1L, newRun.authorizationEpoch(), "freeze the global watermark, not the actor epoch");

    deliverAccountEvent(
        owner,
        Set.of(
            new PluginPromptTaskOrigin(oldNode, oldRun.requestId()),
            new PluginPromptTaskOrigin(newNode, newRun.requestId())));
    assertEquals(CanvasFunctionRunStatus.FAILED, currentRun(oldNode).status());
    assertFalse(hasCanvasWork(oldNode));
    assertEquals(newRun, currentRun(newNode));
    assertTrue(hasCanvasWork(newNode));

    UUID directNode = addFunctionNode(canvasId, "old direct", configWithoutReferences());
    startRun(canvasId, directNode, REQUEST_1);
    disableAndRestore(ACTOR_USER_ID);
    deliverAccountEvent(ACTOR_USER_ID, Set.of());
    assertEquals(CanvasFunctionRunStatus.FAILED, currentRun(directNode).status());
    assertFalse(hasCanvasWork(directNode));
  }

  private void disableAndRestore(UUID account) {
    assertEquals(
        1,
        jdbc.update(
            """
        update studio_user set disabled_at = statement_timestamp(),
          authorization_epoch = nextval('studio_authorization_epoch')
        where id = ? and disabled_at is null
        """,
            account));
    assertEquals(
        1,
        jdbc.update(
            """
        update studio_user set disabled_at = null, reenabled_at = statement_timestamp()
        where id = ? and disabled_at is not null
        """,
            account));
  }

  // Capture the async callback and run it with the listener's own transaction.
  private void deliverAccountEvent(UUID account, Set<PluginPromptTaskOrigin> activeOrigins) {
    var event = new PlatformAccessRevokedEvent.UserDisabled(account);
    var dependencies = RevokedDependencies.account(account, List.of());
    var executions = mock(HarnessRevocationQuery.class);
    Set<UUID> activeRoots =
        activeOrigins.stream().map(PluginPromptTaskService::taskId).collect(Collectors.toSet());
    Set<UUID> spaces = new HashSet<>();
    for (PluginPromptTaskOrigin origin : activeOrigins) {
      spaces.addAll(
          jdbc.queryForList(
              "select space_id from canvas_function_run where node_id = ?",
              UUID.class,
              origin.nodeId()));
    }
    when(executions.dependenciesFor(event)).thenReturn(dependencies);
    when(executions.select(dependencies))
        .thenReturn(new Selection(Set.of(), spaces, activeRoots, Set.of()));
    var dispatcher = mock(PostCommitDispatcher.class);
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(1).run();
              return null;
            })
        .when(dispatcher)
        .submit(any(), any());
    var listener =
        new CanvasAccessRevocationListener(
            runtimeTransactions,
            executions,
            dispatcher,
            new TransactionTemplate(transactionManager));
    listener.onAccessRevoked(event);
  }

  /** 资格可用时提示无效；撤销后的 PENDING Run 失败一次，替换后旧 requestId 提示不能停止新 Run。 */
  @Test
  void pendingRevocationIsIdempotentAndIgnoresOutOfDateHint() {
    AtomicBoolean eligible = new AtomicBoolean(true);
    runtimeTransactions = transactionsFor(catalogSource.source(), chatSpaceAccess(eligible));
    UUID canvasId = addDocument();
    UUID nodeId = addFunctionNode(canvasId, "pending", configWithoutReferences());

    startRun(canvasId, nodeId, REQUEST_1);
    long startedRevision = version(canvasId);

    stopIfRevoked(canvasId, nodeId, REQUEST_1);
    assertEquals(CanvasFunctionRunStatus.READY, currentRun(nodeId).status());
    assertEquals(startedRevision, version(canvasId), "an eligible actor must not be stopped");

    doAnswer(
            invocation -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              return null;
            })
        .when(promptTasks)
        .stop(any(PluginPromptTaskOrigin.class));
    eligible.set(false);
    stopIfRevoked(canvasId, nodeId, REQUEST_1);
    CanvasFunctionRun failed = currentRun(nodeId);
    assertEquals(CanvasFunctionRunStatus.FAILED, failed.status());
    assertEquals("Function Run actor no longer has access to this Canvas", failed.error());
    verify(promptTasks).stop(new PluginPromptTaskOrigin(nodeId, UUID.fromString(REQUEST_1)));
    assertTrue(pinRepository.findByRun(canvasId, nodeId, failed.requestId()).isEmpty());
    long failedRevision = version(canvasId);
    assertEquals(startedRevision + 1, failedRevision);

    // 重复撤销提示不能再次写状态、推进版本或重复清理资源。
    stopIfRevoked(canvasId, nodeId, REQUEST_1);
    assertEquals(failedRevision, version(canvasId));
    assertEquals(CanvasFunctionRunStatus.FAILED, currentRun(nodeId).status());

    eligible.set(true);
    startRun(canvasId, nodeId, REQUEST_2);
    eligible.set(false);
    long replacementRevision = version(canvasId);

    // 旧 requestId 是过期提示，即使当前 actor 已失去资格也不能触碰替代 Run。
    stopIfRevoked(canvasId, nodeId, REQUEST_1);
    CanvasFunctionRun replacement = currentRun(nodeId);
    assertEquals(REQUEST_2, replacement.requestId().toString());
    assertEquals(CanvasFunctionRunStatus.READY, replacement.status());
    assertEquals(replacementRevision, version(canvasId));
  }

  /** SUBMITTED 被撤销后进入 UNKNOWN 并保留已物化目标及 OUTPUT pin，其他 Run 不被该提示影响。 */
  @Test
  void revokedSubmittedRunRetainsMaterializedOutputPinAndLeavesOtherRunAlone() {
    AtomicBoolean eligible = new AtomicBoolean(true);
    runtimeTransactions = transactionsFor(catalogSource.source(), chatSpaceAccess(eligible));
    UUID canvasId = addDocument();
    UUID submittedNodeId = addFunctionNode(canvasId, "submitted", configWithoutReferences());
    UUID otherNodeId = addFunctionNode(canvasId, "other", configWithoutReferences());

    UUID submittedRequestId = UUID.fromString(REQUEST_1);
    ClaimedRun claim = claimStartedRun(canvasId, submittedNodeId, REQUEST_1, UUID.randomUUID());
    CanvasFunctionFrozenRun frozen = decode(claim.run());
    CanvasFunctionFrozenRun submitting =
        transactions.execute(status -> runtimeTransactions.beginSubmit(frozen, claim.leaseToken()));
    CanvasFunctionFrozenRun submitted =
        transactions.execute(
            status ->
                runtimeTransactions.confirmSubmitted(submitting, Map.of(), claim.leaseToken()));
    CanvasResource target =
        materializeTarget(canvasId, submittedNodeId, submitted.requestId(), submitted.output(0));
    startRun(canvasId, otherNodeId, REQUEST_2);
    long beforeRevocation = version(canvasId);

    eligible.set(false);
    stopIfRevoked(canvasId, submittedNodeId, REQUEST_1);

    CanvasFunctionRun unknown = currentRun(submittedNodeId);
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, unknown.status());
    assertEquals("Function Run actor no longer has access to this Canvas", unknown.error());
    verify(promptTasks).stop(new PluginPromptTaskOrigin(submittedNodeId, submittedRequestId));
    assertFalse(runRepository.holdsLease(submittedNodeId, claim.leaseToken()));
    CanvasResource retained = resourceRepository.findById(canvasId, target.id()).orElseThrow();
    assertNull(retained.ownerNodeId());
    assertEquals(1, pinRepository.findByRun(canvasId, submittedNodeId, submittedRequestId).size());
    assertEquals(
        CanvasFunctionResourcePin.Role.OUTPUT,
        pinRepository.findByRun(canvasId, submittedNodeId, submittedRequestId).get(0).role());

    // 撤销提示针对一个 request，不会联带停止同一画布上的另一个排队 request。
    assertEquals(CanvasFunctionRunStatus.READY, currentRun(otherNodeId).status());
    long unknownRevision = version(canvasId);
    assertEquals(beforeRevocation + 1, unknownRevision);

    // UNKNOWN 已退出活动态；重复提示不得清理保留的目标/pin 或再次推进版本。
    stopIfRevoked(canvasId, submittedNodeId, REQUEST_1);
    assertEquals(unknownRevision, version(canvasId));
    assertEquals(1, pinRepository.findByRun(canvasId, submittedNodeId, submittedRequestId).size());
    assertTrue(resourceRepository.findById(canvasId, target.id()).isPresent());
    assertEquals(CanvasFunctionRunStatus.READY, currentRun(otherNodeId).status());
  }

  /** 批量撤权区分待提交和可能已提交的 Run，同一画布只推进一次版本，Work 留给上层统一清理。 */
  @Test
  void bulkRevocationStopsRunsBeforeDeletingWorkAndKeepsUncertainOutput() {
    AtomicBoolean eligible = new AtomicBoolean(true);
    runtimeTransactions = transactionsFor(catalogSource.source(), chatSpaceAccess(eligible));
    UUID canvasId = addDocument();
    UUID submittedNodeId = addFunctionNode(canvasId, "submitted", configWithoutReferences());
    ClaimedRun claim = claimStartedRun(canvasId, submittedNodeId, REQUEST_1, UUID.randomUUID());
    CanvasFunctionFrozenRun submitting =
        transactions.execute(
            status -> runtimeTransactions.beginSubmit(decode(claim.run()), claim.leaseToken()));
    CanvasFunctionFrozenRun submitted =
        transactions.execute(
            status ->
                runtimeTransactions.confirmSubmitted(submitting, Map.of(), claim.leaseToken()));
    CanvasResource target =
        materializeTarget(canvasId, submittedNodeId, submitted.requestId(), submitted.output(0));

    UUID sourceNodeId = addPlainNode(canvasId, "source");
    addBlobResource(canvasId, sourceNodeId, 0, UUID.randomUUID());
    UUID pendingNodeId = addFunctionNode(canvasId, "pending", configWithReference(sourceNodeId));
    CanvasFunctionRun pending = startRun(canvasId, pendingNodeId, REQUEST_2).run();
    assertEquals(1, pinRepository.findByRun(canvasId, pendingNodeId, pending.requestId()).size());

    UUID unaffectedCanvasId = addDocument();
    UUID unaffectedNodeId =
        addFunctionNode(unaffectedCanvasId, "unaffected", configWithoutReferences());
    startRun(unaffectedCanvasId, unaffectedNodeId, REQUEST_1);
    long beforeRevocation = version(canvasId);
    PluginPromptTaskOrigin pendingOrigin =
        new PluginPromptTaskOrigin(pendingNodeId, pending.requestId());
    PluginPromptTaskOrigin submittedOrigin =
        new PluginPromptTaskOrigin(submittedNodeId, submitting.requestId());
    assertEquals(
        Set.of(
            new CanvasFunctionRunTransactions.RunTarget(
                canvasId, pendingNodeId, pending.requestId()),
            new CanvasFunctionRunTransactions.RunTarget(
                canvasId, submittedNodeId, submitting.requestId())),
        Set.copyOf(
            runtimeTransactions.findRevokedPromptRuns(
                List.of(canvasId, unaffectedCanvasId),
                Set.of(
                    PluginPromptTaskService.taskId(pendingOrigin),
                    PluginPromptTaskService.taskId(submittedOrigin)))));

    eligible.set(false);
    transactions.executeWithoutResult(
        status -> {
          List<CanvasFunctionRunTransactions.RunTarget> targets =
              runtimeTransactions.findRevokedRuns(PRINCIPAL.userId(), canvasId);
          List<CanvasFunctionRunTransactions.RunTarget> stopped =
              runtimeTransactions.stopRevokedRuns(targets, Map.of(), Set::of, null);
          assertEquals(
              Set.of(
                  new CanvasFunctionRunTransactions.RunTarget(
                      canvasId, pendingNodeId, pending.requestId()),
                  new CanvasFunctionRunTransactions.RunTarget(
                      canvasId, submittedNodeId, submitting.requestId())),
              Set.copyOf(stopped));
          assertEquals(2, stopped.size());
          assertEquals(beforeRevocation + 1, version(canvasId));
          assertTrue(hasCanvasWork(pendingNodeId));
          assertTrue(hasCanvasWork(submittedNodeId));
          // UNKNOWN remains a matching stop target without another Run or version write.
          assertEquals(
              List.of(
                  new CanvasFunctionRunTransactions.RunTarget(
                      canvasId, submittedNodeId, submitting.requestId())),
              runtimeTransactions.stopRevokedRuns(
                  runtimeTransactions.findRevokedRuns(PRINCIPAL.userId(), canvasId),
                  Map.of(),
                  Set::of,
                  null));
          assertEquals(beforeRevocation + 1, version(canvasId));
          runtimeTransactions.deleteRevokedWork(stopped);
        });

    verifyNoInteractions(promptTasks);
    assertFalse(hasCanvasWork(pendingNodeId));
    assertFalse(hasCanvasWork(submittedNodeId));
    assertTrue(hasCanvasWork(unaffectedNodeId));
    assertEquals(CanvasFunctionRunStatus.READY, currentRun(unaffectedNodeId).status());
    assertEquals(CanvasFunctionRunStatus.FAILED, currentRun(pendingNodeId).status());
    assertTrue(pinRepository.findByRun(canvasId, pendingNodeId, pending.requestId()).isEmpty());
    CanvasFunctionRun unknown = currentRun(submittedNodeId);
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, unknown.status());
    assertEquals(CanvasFunctionSubmitState.SUBMITTED, decode(unknown).submitState());
    assertEquals("Function Run actor no longer has access to this Canvas", unknown.error());
    assertEquals(
        List.of(
            new CanvasFunctionResourcePin(
                canvasId,
                submittedNodeId,
                unknown.requestId(),
                target.id(),
                CanvasFunctionResourcePin.Role.OUTPUT)),
        pinRepository.findByRun(canvasId, submittedNodeId, unknown.requestId()));
    assertTrue(resourceRepository.findById(canvasId, target.id()).isPresent());

    // 即使访问资格恢复，撤权标记也禁止 UNKNOWN 回到调度队列。
    eligible.set(true);
    DomainException denied =
        assertThrows(
            DomainException.class,
            () ->
                transactions.execute(
                    status ->
                        runtimeTransactions.resolve(
                            canvasId,
                            submittedNodeId,
                            REQUEST_1,
                            CanvasFunctionUnknownResolution.RESUME,
                            "original task was found",
                            PRINCIPAL)));
    assertEquals("FUNCTION_RUN_CONFLICT", denied.reason());
    assertEquals("revoked FunctionRun cannot be resumed", denied.getMessage());
    assertEquals(unknown, currentRun(submittedNodeId));
    assertFalse(hasCanvasWork(submittedNodeId));
    assertEquals(beforeRevocation + 1, version(canvasId));
  }

  private boolean hasCanvasWork(UUID nodeId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select exists (select 1 from durable_work where target_kind = 'CANVAS_RUN' and target_id = ?)",
            Boolean.class,
            nodeId));
  }

  private SpaceAccess chatSpaceAccess(AtomicBoolean eligible) {
    SpaceAccess access = mock(SpaceAccess.class);
    when(access.visiblePlacement(any(), any(), any()))
        .thenAnswer(
            invocation ->
                eligible.get()
                    ? Optional.of(new SpaceRelations.Placement(UUID.randomUUID(), null, null))
                    : Optional.empty());
    when(access.lockVisiblePlacement(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              if (!eligible.get() || !users.shareEnabled(invocation.getArgument(0))) {
                throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
              }
              return new SpaceRelations.Placement(invocation.getArgument(2), null, null);
            });
    when(access.lockWritablePlacement(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              if (!eligible.get() || !users.shareEnabled(invocation.getArgument(0))) {
                throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
              }
              return new SpaceRelations.Placement(invocation.getArgument(2), null, null);
            });
    return access;
  }

  private void stopIfRevoked(UUID canvasId, UUID nodeId, String requestId) {
    transactions.executeWithoutResult(
        status -> runtimeTransactions.stopIfRevoked(canvasId, nodeId, UUID.fromString(requestId)));
  }

  private CanvasFunctionRun currentRun(UUID nodeId) {
    return runRepository.findByNodeId(nodeId).orElseThrow();
  }
}
