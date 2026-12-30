package fun.fengwk.kkstudio.harness.runtime.invocation.tool;

import static fun.fengwk.kkstudio.harness.runtime.invocation.tool.ToolInvocationTestData.CALL_ID;
import static fun.fengwk.kkstudio.harness.runtime.invocation.tool.ToolInvocationTestData.call;
import static fun.fengwk.kkstudio.harness.runtime.invocation.tool.ToolInvocationTestData.host;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Instant;
import java.util.List;

/** ToolInvocation 纯 transition 方法以及共享的 transition 校验。 */
class ToolInvocationTransitionTest {

  private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant REQUESTED = CREATED;
  private static final Instant DECIDED = CREATED.plusSeconds(1);
  private static final Instant T1 = CREATED.plusSeconds(1);
  private static final Instant T2 = CREATED.plusSeconds(2);

  private static ToolInvocation ready(int attempt, ToolApproval approval) {
    return invocation(ToolInvocationStatus.READY, attempt, approval, null, null);
  }

  private static ToolInvocation waiting() {
    return invocation(ToolInvocationStatus.WAITING_APPROVAL, 0, undecided(), null, null);
  }

  private static ToolInvocation running(int attempt, ToolApproval approval) {
    return invocation(ToolInvocationStatus.RUNNING, attempt, approval, null, null);
  }

  private static ToolInvocation succeeded(int attempt) {
    return invocation(ToolInvocationStatus.SUCCEEDED, attempt, allowed(), result(), null);
  }

  private static ToolInvocation failed(int attempt) {
    return invocation(ToolInvocationStatus.FAILED, attempt, null, null, error());
  }

  private static ToolInvocation invocation(
      ToolInvocationStatus status,
      int attempt,
      ToolApproval approval,
      ToolResult result,
      ToolInvocationError error) {
    return new ToolInvocation(
        id(1L),
        id(2L),
        id(3L),
        id(1L),
        0,
        call("bash", "{}"),
        host("bash"),
        status,
        attempt,
        approval,
        result,
        error,
        CREATED,
        CREATED,
        null);
  }

  private static ToolApproval undecided() {
    return ToolApproval.request(REQUESTED, null, null);
  }

  private static ToolApproval allowed() {
    return new ToolApproval(
        true, ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, REQUESTED, DECIDED);
  }

  private static ToolApproval denied() {
    return new ToolApproval(
        true, ToolApprovalDecision.DENIED, key(2L), id(50L), null, REQUESTED, DECIDED);
  }

  private static ToolResult result() {
    return new ToolResult(CALL_ID, List.of(), false, "{}");
  }

  private static ToolInvocationError error() {
    return new ToolInvocationError("FAILED", "tool boom");
  }

  @Test
  void markApprovalNotRequiredOnlyFromReadyWithoutApproval() {
    ToolInvocation next = ready(0, null).markApprovalNotRequired(T1);
    assertEquals(ToolInvocationStatus.READY, next.status());
    assertFalse(next.approval().required());
    assertNull(next.approval().decision());
    assertThrows(
        IllegalArgumentException.class, () -> ready(0, allowed()).markApprovalNotRequired(T1));
    assertThrows(IllegalArgumentException.class, () -> waiting().markApprovalNotRequired(T1));
  }

  @Test
  void requestApprovalAsksOnlyFromReadyWithoutApproval() {
    ToolInvocation next = ready(0, null).requestApproval("needs ok", null, T1);
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, next.status());
    assertTrue(next.approval().isUndecided());
    assertEquals(T1, next.approval().requestedAt());
    assertEquals("needs ok", next.approval().reason());
    assertEquals(0, next.attempt());
    assertThrows(
        IllegalArgumentException.class, () -> ready(0, allowed()).requestApproval(null, null, T1));
    assertThrows(IllegalArgumentException.class, () -> waiting().requestApproval(null, null, T1));
  }

  @Test
  void decideApprovalAllowsBackToReady() {
    ToolInvocation next =
        waiting().decideApproval(ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, DECIDED, T1);
    assertEquals(ToolInvocationStatus.READY, next.status());
    assertEquals(ToolApprovalDecision.ALLOWED, next.approval().decision());
    assertEquals(key(1L), next.approval().decisionId());
    assertEquals(REQUESTED, next.approval().requestedAt());
    assertEquals(DECIDED, next.approval().decidedAt());
    assertNull(next.error());
  }

  @Test
  void decideApprovalDeniesToFailedWithDeterministicError() {
    ToolInvocation next =
        waiting()
            .decideApproval(
                ToolApprovalDecision.DENIED, key(2L), id(50L), "not allowed", DECIDED, T1);
    assertEquals(ToolInvocationStatus.FAILED, next.status());
    assertEquals(ToolApprovalDecision.DENIED, next.approval().decision());
    assertEquals("DENIED", next.error().kind());
    assertEquals("not allowed", next.error().message());
    assertEquals(0, next.attempt());
  }

  @Test
  void decideApprovalUsesModelVisibleDefaultWhenDenialReasonIsMissing() {
    // 缺少可选拒绝原因时，终态错误会以固定默认文本进入工具结果。
    ToolInvocation next =
        waiting().decideApproval(ToolApprovalDecision.DENIED, key(2L), id(50L), null, DECIDED, T1);
    assertEquals("denied by user", next.error().message());
  }

  @Test
  void decideApprovalIsExactIdempotentAndConflictsOnRewrites() {
    ToolInvocation decided =
        waiting().decideApproval(ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, DECIDED, T1);
    // 完全相同的 decision payload 重放是 idempotent 的
    ToolInvocation replay =
        decided.decideApproval(ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, DECIDED, T2);
    assertEquals(decided.approval(), replay.approval());
    assertEquals(ToolInvocationStatus.READY, replay.status());
    // 相同 decisionId 但不同 payload 视为冲突
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decided.decideApproval(
                ToolApprovalDecision.ALLOWED, key(1L), id(51L), null, DECIDED, T2));
    // 已存在但不同的 decision 视为冲突
    assertThrows(
        IllegalArgumentException.class,
        () ->
            decided.decideApproval(
                ToolApprovalDecision.DENIED, key(9L), id(50L), null, DECIDED, T2));
    // DENIED 终态下的 replay 也是 idempotent 的：每个 decision 事实都保持冻结，只有
    // invocation 的 updatedAt 前进到 replay 时间
    ToolInvocation deniedTerminal =
        waiting().decideApproval(ToolApprovalDecision.DENIED, key(2L), id(50L), null, DECIDED, T1);
    ToolInvocation deniedReplay =
        deniedTerminal.decideApproval(
            ToolApprovalDecision.DENIED, key(2L), id(50L), null, DECIDED, T2);
    assertEquals(deniedTerminal.status(), deniedReplay.status());
    assertEquals(deniedTerminal.attempt(), deniedReplay.attempt());
    assertEquals(deniedTerminal.approval(), deniedReplay.approval());
    assertEquals(deniedTerminal.error(), deniedReplay.error());
    assertEquals(T2, deniedReplay.updatedAt());
    // 没有 approval 时 decide 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ready(0, null)
                .decideApproval(ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, DECIDED, T1));
  }

  @Test
  void markRunningStartsReadyWithCompletedPreflightAndAdvancesAttemptByOne() {
    ToolInvocation notRequired = ready(0, null).markApprovalNotRequired(T1).markRunning(T2);
    assertEquals(ToolInvocationStatus.RUNNING, notRequired.status());
    assertEquals(1, notRequired.attempt());
    ToolInvocation allowedRun = ready(2, allowed()).markRunning(T1);
    assertEquals(ToolInvocationStatus.RUNNING, allowedRun.status());
    assertEquals(3, allowedRun.attempt());
    assertEquals(allowed(), allowedRun.approval());
    // 没有完成 preflight approval，或不是 READY，都不能启动。
    assertThrows(IllegalArgumentException.class, () -> ready(0, null).markRunning(T1));
    assertThrows(IllegalArgumentException.class, () -> running(1, allowed()).markRunning(T1));
    assertThrows(IllegalArgumentException.class, () -> waiting().markRunning(T1));
  }

  @Test
  void succeedCompletesRunning() {
    ToolInvocation next = running(1, allowed()).succeed(result(), T1);
    assertEquals(ToolInvocationStatus.SUCCEEDED, next.status());
    assertEquals(1, next.attempt());
    assertEquals(result(), next.result());
    assertEquals(allowed(), next.approval());
    assertThrows(IllegalArgumentException.class, () -> ready(0, null).succeed(result(), T1));
  }

  @Test
  void failTerminatesFromReadyAndRunningKeepingAttempt() {
    assertEquals(ToolInvocationStatus.FAILED, ready(0, null).fail(error(), T1).status());
    assertEquals(0, ready(0, null).fail(error(), T1).attempt());
    assertEquals(2, running(2, allowed()).fail(error(), T1).attempt());
    assertThrows(IllegalArgumentException.class, () -> succeeded(1).fail(error(), T1));
    // WAITING_APPROVAL 不能直接 fail：必须先把未决 approval decide 为（DENIED ->
    // FAILED）或 stop 为 CANCELLED
    assertThrows(IllegalArgumentException.class, () -> waiting().fail(error(), T1));
  }

  @Test
  void cancelTerminatesFromWaitingReadyAndRunning() {
    assertEquals(ToolInvocationStatus.CANCELLED, waiting().cancel(error(), T1).status());
    assertEquals(0, waiting().cancel(error(), T1).attempt());
    assertTrue(waiting().cancel(error(), T1).approval().isUndecided());
    assertEquals(0, ready(0, null).cancel(error(), T1).attempt());
    assertEquals(2, running(2, allowed()).cancel(error(), T1).attempt());
    assertThrows(IllegalArgumentException.class, () -> succeeded(1).cancel(error(), T1));
  }

  @Test
  void retryReadyReturnsToReadyKeepingAttemptAndApproval() {
    ToolInvocation next = running(2, allowed()).retryReady(T1);
    assertEquals(ToolInvocationStatus.READY, next.status());
    assertEquals(2, next.attempt());
    assertEquals(allowed(), next.approval());
    assertNull(next.result());
    assertNull(next.error());
    assertThrows(IllegalArgumentException.class, () -> ready(0, null).retryReady(T1));
    assertThrows(IllegalArgumentException.class, () -> waiting().retryReady(T1));
    assertThrows(IllegalArgumentException.class, () -> succeeded(1).retryReady(T1));
  }

  @Test
  void approvalMayOnlyBeIntroducedAsNotRequiredOrUndecidedRequest() {
    ToolInvocation stored = ready(0, null);
    // 从 null 的存储 approval 直接注入已决定的 approval 被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, ready(0, allowed())));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, ready(0, denied())));
    // READY 携带 not-required 转为 READY，以及 READY 携带 undecided 转为 WAITING_APPROVAL 都是合法的
    ToolInvocation.validateTransition(stored, stored.markApprovalNotRequired(T1));
    ToolInvocation.validateTransition(stored, stored.requestApproval("why", null, T1));
    // 在其他任何边上引入 approval 均被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                stored, invocation(ToolInvocationStatus.FAILED, 0, undecided(), null, error())));
  }

  @Test
  void undecidedDecisionMustMatchItsStatus() {
    ToolInvocation stored = waiting();
    ToolApproval allowedDecision =
        stored.approval().decide(ToolApprovalDecision.ALLOWED, key(1L), id(50L), null, DECIDED);
    ToolApproval deniedDecision =
        stored.approval().decide(ToolApprovalDecision.DENIED, key(2L), id(50L), null, DECIDED);
    // ALLOWED 必须恢复为 READY，DENIED 必须以 FAILED 终止
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                stored,
                invocation(ToolInvocationStatus.FAILED, 0, allowedDecision, null, error())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                stored, invocation(ToolInvocationStatus.READY, 0, deniedDecision, null, null)));
    // 匹配的 status 迁移保持合法
    ToolInvocation.validateTransition(
        stored, invocation(ToolInvocationStatus.READY, 0, allowedDecision, null, null));
    ToolInvocation.validateTransition(
        stored, invocation(ToolInvocationStatus.FAILED, 0, deniedDecision, null, error()));
    // WAITING -> CANCELLED 保留完全相同的未决 approval（Stop）
    ToolInvocation.validateTransition(stored, stored.cancel(error(), T1));
    // WAITING 携带完全相同的未决 approval 直接转为 FAILED 被拒绝（无直接 fail 路径）
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                stored, invocation(ToolInvocationStatus.FAILED, 0, undecided(), null, error())));
  }

  @Test
  void unknownKeepsTheConfirmedAttemptAndOnlyFromRunning() {
    ToolInvocation fromRunning = running(2, allowed()).unknown(error(), T1);
    assertEquals(ToolInvocationStatus.UNKNOWN, fromRunning.status());
    assertEquals(2, fromRunning.attempt());
    assertThrows(IllegalArgumentException.class, () -> ready(0, null).unknown(error(), T1));
    assertThrows(IllegalArgumentException.class, () -> waiting().unknown(error(), T1));
  }

  @Test
  void staleClockKeepsApprovalAndTimeAcrossRetry() {
    ToolInvocation ready = withUpdatedAt(ready(0, allowed()), T2);
    Instant early = T2.minusMillis(1);
    ToolInvocation regressed = withUpdatedAt(ready.markRunning(T2), early);
    assertThrows(
        IllegalArgumentException.class, () -> ToolInvocation.validateTransition(ready, regressed));
    ToolInvocation running = ready.markRunning(early);
    assertEquals(T2, running.updatedAt());
    assertEquals(1, running.attempt());
    ToolInvocation retry = running.retryReady(early);
    assertEquals(1, retry.attempt());
    assertEquals(ready.approval(), retry.approval());
    assertEquals(T2, retry.updatedAt());
    ToolInvocation restarted = retry.markRunning(T2);
    assertEquals(2, restarted.attempt());
    assertEquals(T2, restarted.succeed(result(), T2).updatedAt());
  }

  @Test
  void validateTransitionAcceptsExactReplayAndRejectsIdentityChanges() {
    ToolInvocation stored = withUpdatedAt(ready(0, null), T1);
    ToolInvocation.validateTransition(stored, stored);
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, withId(stored, id(2L))));
    ToolInvocation changedCall = withChangedCall(stored);
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, changedCall));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, withCreatedAt(stored)));
  }

  @Test
  void validateTransitionRejectsIllegalStatusMovesAttemptDeltasAndApprovalMutation() {
    ToolInvocation stored = ready(0, null);
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(stored, running(1, allowed())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                stored, invocation(ToolInvocationStatus.UNKNOWN, 1, allowed(), null, error())));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(ready(1, allowed()), running(3, allowed())));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(running(1, allowed()), succeeded(2)));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(succeeded(1), failed(1)));
    // approval 修改：未决 approval 改为不同的请求时间、已决定 approval 重写
    ToolInvocation undecidedStored = waiting();
    ToolApproval otherRequest = ToolApproval.request(REQUESTED.plusSeconds(5), null, null);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                undecidedStored, withApproval(undecidedStored, otherRequest)));
    ToolInvocation decidedStored = running(1, allowed());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ToolInvocation.validateTransition(
                decidedStored, withApproval(decidedStored, denied())));
    // 已决定 approval 即使 decision 相同但 reason 不同也视为不可变
    ToolApproval otherAllowed =
        new ToolApproval(
            true, ToolApprovalDecision.ALLOWED, key(1L), id(50L), "new reason", REQUESTED, DECIDED);
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(ready(0, allowed()), ready(0, otherAllowed)));
  }

  @Test
  void validateTransitionRejectsTerminalFactMutation() {
    ToolInvocation succeeded = succeeded(1);
    ToolInvocation changedResult =
        new ToolInvocation(
            succeeded.id(),
            succeeded.threadId(),
            succeeded.turnStartEntryId(),
            succeeded.assistantEntryId(),
            succeeded.callIndex(),
            succeeded.call(),
            succeeded.binding(),
            succeeded.status(),
            succeeded.attempt(),
            succeeded.approval(),
            new ToolResult(CALL_ID, List.of(new TextResultContent("different")), false, "{}"),
            succeeded.error(),
            succeeded.createdAt(),
            T1,
            null);
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolInvocation.validateTransition(succeeded, changedResult));
  }

  private static ToolInvocation withId(ToolInvocation source, Long id) {
    return new ToolInvocation(
        id,
        source.threadId(),
        source.turnStartEntryId(),
        source.assistantEntryId(),
        source.callIndex(),
        source.call(),
        source.binding(),
        source.status(),
        source.attempt(),
        source.approval(),
        source.result(),
        source.error(),
        source.createdAt(),
        T1,
        null);
  }

  private static ToolInvocation withChangedCall(ToolInvocation source) {
    return new ToolInvocation(
        source.id(),
        source.threadId(),
        source.turnStartEntryId(),
        source.assistantEntryId(),
        source.callIndex(),
        call("bash", "{\"command\":\"other\"}"),
        source.binding(),
        source.status(),
        source.attempt(),
        source.approval(),
        source.result(),
        source.error(),
        source.createdAt(),
        T1,
        null);
  }

  private static ToolInvocation withCreatedAt(ToolInvocation source) {
    return new ToolInvocation(
        source.id(),
        source.threadId(),
        source.turnStartEntryId(),
        source.assistantEntryId(),
        source.callIndex(),
        source.call(),
        source.binding(),
        source.status(),
        source.attempt(),
        source.approval(),
        source.result(),
        source.error(),
        T1,
        T1,
        null);
  }

  private static ToolInvocation withApproval(ToolInvocation source, ToolApproval approval) {
    return new ToolInvocation(
        source.id(),
        source.threadId(),
        source.turnStartEntryId(),
        source.assistantEntryId(),
        source.callIndex(),
        source.call(),
        source.binding(),
        source.status(),
        source.attempt(),
        approval,
        source.result(),
        source.error(),
        source.createdAt(),
        T1,
        null);
  }

  private static ToolInvocation withUpdatedAt(ToolInvocation source, Instant updatedAt) {
    return new ToolInvocation(
        source.id(),
        source.threadId(),
        source.turnStartEntryId(),
        source.assistantEntryId(),
        source.callIndex(),
        source.call(),
        source.binding(),
        source.status(),
        source.attempt(),
        source.approval(),
        source.result(),
        source.error(),
        source.createdAt(),
        updatedAt,
        null);
  }
}
