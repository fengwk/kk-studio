package fun.fengwk.kkstudio.harness.runtime.execution;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

/** 执行退出事实的外部边界：完整 identity、kind/state 证据、远端父代与 canonical 持久字段。 */
class ExecutionExitFactTest {

  private static final Long TOOL_EXECUTION_ID = TestIds.id(101L);
  private static final Long MODEL_EXECUTION_ID = TestIds.id(102L);
  private static final Long REMOTE_EXECUTION_ID = TestIds.id(103L);
  private static final Long OTHER_EXECUTION_ID = TestIds.id(105L);
  private static final Long OTHER_PARENT_ID = TestIds.id(104L);
  private static final Long THREAD_ID = TestIds.id(201L);
  private static final Long OTHER_THREAD_ID = TestIds.id(202L);
  private static final Long TURN_START_ID = TestIds.id(203L);
  private static final Long OTHER_TURN_START_ID = TestIds.id(204L);
  private static final Long INVOCATION_ID = TestIds.id(301L);
  private static final Long OTHER_INVOCATION_ID = TestIds.id(302L);
  private static final UUID LEASE = UUID.randomUUID();
  private static final UUID OTHER_LEASE = UUID.randomUUID();
  private static final EnvironmentId ENV = EnvironmentId.of(TestIds.id(501L));
  private static final EnvironmentId OTHER_ENV = EnvironmentId.of(TestIds.id(502L));
  private static final Instant REGISTERED_AT = Instant.parse("2026-07-01T00:00:00.123Z");
  private static final Instant CONFIRMED_AT = REGISTERED_AT.plusSeconds(1);

  @Test
  void jobExitPreservesExternalIdentityThroughRevocationAbandonmentAndConfirmation() {
    ExecutionExitFact job = job(ENV, null);
    ExecutionExitFact revoked = job.markAccessRevoked(CONFIRMED_AT);
    ExecutionExitFact abandoned = revoked.abandon(CONFIRMED_AT);
    ExecutionExitFact confirmed =
        abandoned.confirm(ExecutionExitState.REMOTE_ACKNOWLEDGED, CONFIRMED_AT);
    assertTrue(job.identity().equals(confirmed.identity()));
    assertEquals(CONFIRMED_AT, confirmed.accessRevokedAt());
    assertEquals(CONFIRMED_AT, confirmed.abandonedAt());
    assertEquals("process.exec", confirmed.capability());
    ExecutionExitJournalRecord proof =
        ExecutionExitJournalRecord.exitProof(
            abandoned, ExecutionExitState.REMOTE_ACKNOWLEDGED, CONFIRMED_AT);
    assertTrue(proof.identity().equals(job.identity()));
    assertTrue(proof.expected(REGISTERED_AT).identity().equals(job.identity()));
    assertThrows(NullPointerException.class, () -> job(null, null));
    assertThrows(IllegalArgumentException.class, () -> job(ENV, OTHER_PARENT_ID));
    assertThrows(
        IllegalArgumentException.class,
        () -> job.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT));
    assertThrows(
        IllegalArgumentException.class,
        () -> job.confirm(ExecutionExitState.OWNER_EXITED, CONFIRMED_AT));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ExecutionExitJournalRecord.exitProof(
                job, ExecutionExitState.OWNER_EXITED, CONFIRMED_AT));
  }

  private static ExecutionExitFact job(EnvironmentId environmentId, Long parentId) {
    return ExecutionExitFixtures.fact(
        REMOTE_EXECUTION_ID,
        THREAD_ID,
        TURN_START_ID,
        INVOCATION_ID,
        1,
        LEASE,
        ExecutionExitKind.JOB,
        parentId,
        environmentId,
        "process.exec",
        ExecutionExitState.UNCONFIRMED,
        REGISTERED_AT,
        null,
        null,
        null);
  }

  @Test
  void buildsValidDriverToolAndRemoteFacts() {
    assertEquals(ExecutionExitKind.DRIVER, model().kind());
    assertEquals(ExecutionExitKind.TOOL, tool().kind());
    assertEquals(ExecutionExitKind.REMOTE, remote().kind());
    assertEquals(TOOL_EXECUTION_ID, remote().parentExecutionId());
    assertEquals(ENV, remote().environmentId());
    assertNull(model().environmentId());
    assertNull(tool().environmentId());
  }

  @Test
  void turnStartAssociationIsIdentityAndSurvivesStateTransitions() {
    ExecutionExitFact associated =
        ExecutionExitFixtures.fact(
            TOOL_EXECUTION_ID,
            THREAD_ID,
            TURN_START_ID,
            INVOCATION_ID,
            1,
            LEASE,
            ExecutionExitKind.TOOL,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            REGISTERED_AT,
            null,
            null);
    ExecutionExitFact reassociated =
        ExecutionExitFixtures.fact(
            TOOL_EXECUTION_ID,
            THREAD_ID,
            OTHER_TURN_START_ID,
            INVOCATION_ID,
            1,
            LEASE,
            ExecutionExitKind.TOOL,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            REGISTERED_AT,
            null,
            null);

    assertFalse(associated.identity().equals(reassociated.identity()));
    assertEquals(
        TURN_START_ID,
        associated.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT).turnStartEntryId());
    assertEquals(TURN_START_ID, associated.abandon(CONFIRMED_AT).turnStartEntryId());
  }

  @Test
  void identityEqualityIgnoresRegistrationAndConfirmationEvidence() {
    ExecutionExitFact tool = tool();
    ExecutionExitFact laterRegistration =
        toolAt(ExecutionExitState.UNCONFIRMED, REGISTERED_AT.plusMillis(1), null);
    ExecutionExitFact confirmed = tool.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT);

    assertTrue(tool.identity().equals(laterRegistration.identity()));
    assertTrue(laterRegistration.identity().equals(tool.identity()));
    assertTrue(tool.identity().equals(confirmed.identity()));
    assertTrue(confirmed.identity().equals(tool.identity()));
  }

  @Test
  void accessRevocationMarkerIsOrthogonalAndSurvivesStateTransitions() {
    Instant revokedAt = REGISTERED_AT.plusMillis(2);
    ExecutionExitFact fact = tool();
    ExecutionExitFact marked = fact.markAccessRevoked(revokedAt);

    assertEquals(ExecutionExitState.UNCONFIRMED, marked.state());
    assertNull(marked.confirmedAt());
    assertNull(marked.abandonedAt());
    assertEquals(revokedAt, marked.accessRevokedAt());
    assertTrue(marked.identity().equals(fact.identity()));
    assertSame(marked, marked.markAccessRevoked(revokedAt.plusMillis(1)));
    Instant later = revokedAt.plusSeconds(1);
    assertEquals(revokedAt, marked.abandon(later).accessRevokedAt());
    assertEquals(marked.abandon(later), fact.abandon(later).markAccessRevoked(revokedAt));
    assertEquals(
        revokedAt, marked.confirm(ExecutionExitState.STUDIO_EXITED, later).accessRevokedAt());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            fact.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT)
                .markAccessRevoked(revokedAt));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("identityMismatches")
  void identityEqualityRejectsEveryIdentityMismatch(
      String field, ExecutionExitFact fact, ExecutionExitFact mismatched) {
    assertFalse(fact.identity().equals(mismatched.identity()), field);
    assertFalse(mismatched.identity().equals(fact.identity()), field);
  }

  static Stream<Arguments> identityMismatches() {
    ExecutionExitFact remote = remote();
    return Stream.of(
        Arguments.of(
            "executionId",
            remote,
            unconfirmed(
                OTHER_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID)),
        Arguments.of(
            "threadId",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                OTHER_THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID)),
        Arguments.of(
            "invocationId",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                OTHER_INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID)),
        Arguments.of(
            "attempt",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                2,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID)),
        Arguments.of(
            "ownerLeaseToken",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                OTHER_LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID)),
        // DRIVER/TOOL 都是合法的无父代事实；kind 负例不能同时改变 parent，否则会掩盖漏掉 kind 的比较。
        Arguments.of(
            "kind",
            tool(),
            unconfirmed(
                TOOL_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.DRIVER,
                null)),
        Arguments.of(
            "parentExecutionId",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                OTHER_PARENT_ID)),
        Arguments.of(
            "environmentId",
            remote,
            unconfirmed(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID,
                OTHER_ENV)));
  }

  @Test
  void rejectsInvalidEnvironmentIdCombinations() {
    // REMOTE 必须提供 environmentId
    assertThrows(
        NullPointerException.class,
        () ->
            fact(
                REMOTE_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.REMOTE,
                TOOL_EXECUTION_ID,
                null,
                ExecutionExitState.UNCONFIRMED,
                REGISTERED_AT,
                null));

    // DRIVER 不能提供 environmentId
    assertThrows(
        IllegalArgumentException.class,
        () ->
            fact(
                MODEL_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.DRIVER,
                null,
                ENV,
                ExecutionExitState.UNCONFIRMED,
                REGISTERED_AT,
                null));

    // TOOL 不能提供 environmentId
    assertThrows(
        IllegalArgumentException.class,
        () ->
            fact(
                TOOL_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                LEASE,
                ExecutionExitKind.TOOL,
                null,
                ENV,
                ExecutionExitState.UNCONFIRMED,
                REGISTERED_AT,
                null));
  }

  @Test
  void rejectsKindStateCombinationsInBothDirections() {
    assertThrows(
        IllegalArgumentException.class,
        () -> toolAt(ExecutionExitState.REMOTE_ACKNOWLEDGED, REGISTERED_AT, CONFIRMED_AT));
    assertThrows(
        IllegalArgumentException.class,
        () -> model().confirm(ExecutionExitState.REMOTE_ACKNOWLEDGED, CONFIRMED_AT));
    ExecutionExitFact agent =
        unconfirmed(
            TOOL_EXECUTION_ID, THREAD_ID, INVOCATION_ID, 1, LEASE, ExecutionExitKind.DRIVER, null);
    assertThrows(
        IllegalArgumentException.class,
        () -> agent.confirm(ExecutionExitState.REMOTE_ACKNOWLEDGED, CONFIRMED_AT));
    assertDoesNotThrow(() -> agent.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT));
    assertThrows(
        IllegalArgumentException.class,
        () -> remote().confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT));
  }

  @Test
  void acceptsNotStartedForLocalAndRemoteGenerations() {
    ExecutionExitFact local = toolAt(ExecutionExitState.NOT_STARTED, REGISTERED_AT, CONFIRMED_AT);
    ExecutionExitFact remote =
        remoteAt(ExecutionExitState.NOT_STARTED, REGISTERED_AT, CONFIRMED_AT);

    assertEquals(ExecutionExitState.NOT_STARTED, local.state());
    assertEquals(ExecutionExitState.NOT_STARTED, remote.state());
  }

  @Test
  void ownerExitIsRealEvidenceForLocalGenerationsOnly() {
    ExecutionExitFact ownerExited = tool().confirm(ExecutionExitState.OWNER_EXITED, CONFIRMED_AT);
    assertEquals(ExecutionExitState.OWNER_EXITED, ownerExited.state());
    assertTrue(ownerExited.state().confirmed());
    assertEquals(CONFIRMED_AT, ownerExited.confirmedAt());
    assertSame(
        ownerExited,
        ownerExited.confirm(ExecutionExitState.OWNER_EXITED, CONFIRMED_AT.plusSeconds(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> ownerExited.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT.plusSeconds(1)));

    assertThrows(
        IllegalArgumentException.class,
        () -> remote().confirm(ExecutionExitState.OWNER_EXITED, CONFIRMED_AT));

    ExecutionExitFact abandoned = tool().abandon(REGISTERED_AT.plusMillis(5));
    ExecutionExitFact upgraded = abandoned.confirm(ExecutionExitState.OWNER_EXITED, CONFIRMED_AT);
    assertEquals(ExecutionExitState.OWNER_EXITED, upgraded.state());
    assertEquals(REGISTERED_AT.plusMillis(5), upgraded.abandonedAt());
  }

  @Test
  void confirmedEvidenceIsIdempotentAndCannotBeRewritten() {
    ExecutionExitFact confirmed = tool().confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT);

    assertSame(confirmed, confirmed.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT));
    assertSame(
        confirmed,
        confirmed.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT.plusSeconds(30)));
    assertEquals(CONFIRMED_AT, confirmed.confirmedAt());
    assertThrows(
        IllegalArgumentException.class,
        () -> confirmed.confirm(ExecutionExitState.NOT_STARTED, CONFIRMED_AT.plusSeconds(1)));
    assertEquals(ExecutionExitState.STUDIO_EXITED, confirmed.state());
    assertThrows(
        IllegalArgumentException.class,
        () -> confirmed.confirm(ExecutionExitState.UNCONFIRMED, CONFIRMED_AT.plusSeconds(1)));
  }

  @Test
  void abandonmentIsExplicitIdempotentAndUpgradeableByRealEvidence() {
    ExecutionExitFact abandoned = tool().abandon(REGISTERED_AT.plusMillis(10));
    assertEquals(ExecutionExitState.ABANDONED, abandoned.state());
    assertFalse(abandoned.state().confirmed());
    assertNull(abandoned.confirmedAt());
    assertEquals(REGISTERED_AT.plusMillis(10), abandoned.abandonedAt());
    assertSame(abandoned, abandoned.abandon(REGISTERED_AT.plusMillis(20)));

    ExecutionExitFact upgraded = abandoned.confirm(ExecutionExitState.STUDIO_EXITED, CONFIRMED_AT);
    assertEquals(ExecutionExitState.STUDIO_EXITED, upgraded.state());
    assertEquals(CONFIRMED_AT, upgraded.confirmedAt());
    assertEquals(abandoned.abandonedAt(), upgraded.abandonedAt());
    assertThrows(
        IllegalArgumentException.class, () -> upgraded.abandon(CONFIRMED_AT.plusMillis(1)));
  }

  @Test
  void realEvidenceObservedBeforeAbandonmentIsStillValidAndNotRewritten() {
    // 测试意图：观测时间可以早于用户放弃时刻；两者各自只需不早于登记，不能为排序伪造时间。
    ExecutionExitFact abandoned = tool().abandon(REGISTERED_AT.plusMillis(10));
    ExecutionExitFact upgraded =
        abandoned.confirm(ExecutionExitState.STUDIO_EXITED, REGISTERED_AT.plusMillis(5));
    assertEquals(REGISTERED_AT.plusMillis(5), upgraded.confirmedAt());
    assertEquals(REGISTERED_AT.plusMillis(10), upgraded.abandonedAt());
    assertEquals(ExecutionExitState.STUDIO_EXITED, upgraded.state());
  }

  @Test
  void remoteParentMustBeTheSameGenerationToolDriverOrLocalTurn() {
    ExecutionExitFact remote = remote();
    ExecutionExitFact tool = tool();
    ExecutionExitFact agentParent =
        unconfirmed(
            TOOL_EXECUTION_ID, THREAD_ID, INVOCATION_ID, 1, LEASE, ExecutionExitKind.DRIVER, null);
    // kk-cli operations issued inside a Local turn hang off that turn's own execution.
    ExecutionExitFact localTurnParent =
        unconfirmed(
            TOOL_EXECUTION_ID,
            THREAD_ID,
            INVOCATION_ID,
            1,
            LEASE,
            ExecutionExitKind.LOCAL_EXECUTION,
            null,
            ENV);

    assertDoesNotThrow(() -> remote.requireRemoteParent(tool));
    assertDoesNotThrow(() -> remote.requireRemoteParent(agentParent));
    assertDoesNotThrow(() -> remote.requireRemoteParent(localTurnParent));
    // REMOTE 不能作为父代，即使其余 identity 与合法父代一致。
    ExecutionExitFact remoteParent =
        unconfirmed(
            TOOL_EXECUTION_ID,
            THREAD_ID,
            INVOCATION_ID,
            1,
            LEASE,
            ExecutionExitKind.REMOTE,
            OTHER_PARENT_ID);
    assertEquals(
        "remote execution parent must be the same generation's TOOL, DRIVER or LOCAL_EXECUTION execution",
        assertThrows(IllegalArgumentException.class, () -> remote.requireRemoteParent(remoteParent))
            .getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            remote.requireRemoteParent(
                unconfirmed(
                    TOOL_EXECUTION_ID,
                    OTHER_THREAD_ID,
                    INVOCATION_ID,
                    1,
                    LEASE,
                    ExecutionExitKind.TOOL,
                    null)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            remote.requireRemoteParent(
                unconfirmed(
                    TOOL_EXECUTION_ID,
                    THREAD_ID,
                    INVOCATION_ID,
                    2,
                    LEASE,
                    ExecutionExitKind.TOOL,
                    null)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            remote.requireRemoteParent(
                unconfirmed(
                    TOOL_EXECUTION_ID,
                    THREAD_ID,
                    INVOCATION_ID,
                    1,
                    OTHER_LEASE,
                    ExecutionExitKind.TOOL,
                    null)));
  }

  @Test
  void rejectsMissingLeaseAndNonPositiveAttempt() {
    assertThrows(
        NullPointerException.class,
        () ->
            unconfirmed(
                TOOL_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                1,
                null,
                ExecutionExitKind.TOOL,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            unconfirmed(
                TOOL_EXECUTION_ID,
                THREAD_ID,
                INVOCATION_ID,
                0,
                LEASE,
                ExecutionExitKind.TOOL,
                null));
  }

  @Test
  void rejectsNonMillisecondAndContradictoryTimestamps() {
    Instant subMillisecond = REGISTERED_AT.plusNanos(1);

    assertThrows(
        IllegalArgumentException.class,
        () -> toolAt(ExecutionExitState.UNCONFIRMED, subMillisecond, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> toolAt(ExecutionExitState.STUDIO_EXITED, REGISTERED_AT, subMillisecond));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            toolAt(ExecutionExitState.STUDIO_EXITED, REGISTERED_AT, REGISTERED_AT.minusMillis(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> toolAt(ExecutionExitState.UNCONFIRMED, REGISTERED_AT, CONFIRMED_AT));
    assertThrows(
        IllegalArgumentException.class,
        () -> tool().confirm(ExecutionExitState.STUDIO_EXITED, subMillisecond));
  }

  private static ExecutionExitFact model() {
    return unconfirmed(
        MODEL_EXECUTION_ID, THREAD_ID, INVOCATION_ID, 1, LEASE, ExecutionExitKind.DRIVER, null);
  }

  private static ExecutionExitFact tool() {
    return unconfirmed(
        TOOL_EXECUTION_ID, THREAD_ID, INVOCATION_ID, 1, LEASE, ExecutionExitKind.TOOL, null);
  }

  private static ExecutionExitFact remote() {
    return unconfirmed(
        REMOTE_EXECUTION_ID,
        THREAD_ID,
        INVOCATION_ID,
        1,
        LEASE,
        ExecutionExitKind.REMOTE,
        TOOL_EXECUTION_ID);
  }

  private static ExecutionExitFact toolAt(
      ExecutionExitState state, Instant registeredAt, Instant confirmedAt) {
    return fact(
        TOOL_EXECUTION_ID,
        THREAD_ID,
        INVOCATION_ID,
        1,
        LEASE,
        ExecutionExitKind.TOOL,
        null,
        state,
        registeredAt,
        confirmedAt);
  }

  private static ExecutionExitFact remoteAt(
      ExecutionExitState state, Instant registeredAt, Instant confirmedAt) {
    return fact(
        REMOTE_EXECUTION_ID,
        THREAD_ID,
        INVOCATION_ID,
        1,
        LEASE,
        ExecutionExitKind.REMOTE,
        TOOL_EXECUTION_ID,
        state,
        registeredAt,
        confirmedAt);
  }

  private static ExecutionExitFact unconfirmed(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId) {
    return unconfirmed(
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        kind == ExecutionExitKind.REMOTE ? ENV : null);
  }

  private static ExecutionExitFact unconfirmed(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId) {
    return fact(
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        ExecutionExitState.UNCONFIRMED,
        REGISTERED_AT,
        null);
  }

  private static ExecutionExitFact fact(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt) {
    return fact(
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        kind == ExecutionExitKind.REMOTE ? ENV : null,
        state,
        registeredAt,
        confirmedAt);
  }

  private static ExecutionExitFact fact(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt) {
    return ExecutionExitFixtures.fact(
        executionId,
        threadId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        state,
        registeredAt,
        confirmedAt,
        null);
  }
}
