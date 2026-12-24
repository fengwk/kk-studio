package fun.fengwk.kkstudio.harness.runtime.thread.command;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** ThreadCommand identity、derived-state 与 durable marker 不变量。 */
class ThreadCommandTest {

  private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant CANCELLED = CREATED.plusSeconds(1);
  private static final UUID STOP_REQUEST = id(88L);

  @Test
  void derivesStateWithoutPersistingStatusOrAppliedAt() {
    ThreadCommand queued = command(1L, 1L, 1L, null, null, null);
    ThreadCommand applied = command(2L, 1L, 2L, id(99), null, null);
    ThreadCommand cancelled = command(3L, 1L, 3L, null, STOP_REQUEST, CANCELLED);

    assertEquals(ThreadCommandState.QUEUED, queued.state());
    assertEquals(ThreadCommandState.APPLIED, applied.state());
    assertEquals(ThreadCommandState.CANCELLED, cancelled.state());
    assertEquals(ThreadCommandType.SET_EXECUTION, queued.type());
    assertFalse(queued.state().isTerminal());
    assertTrue(applied.state().isTerminal());
    assertTrue(cancelled.state().isTerminal());
    assertEquals(
        List.of(
            "threadId",
            "sequence",
            "type",
            "payload",
            "idempotencyKey",
            "requestHash",
            "appliedEntryId",
            "stopRequestId",
            "cancelledAt",
            "createdAt",
            "submittedBy"),
        List.of(ThreadCommand.class.getRecordComponents()).stream()
            .map(RecordComponent::getName)
            .toList());
  }

  @Test
  void rejectsInvalidIdentitySequenceAndTerminalMarkers() {
    assertThrows(IllegalArgumentException.class, () -> command(1L, 1L, 0L, null, null, null));
    assertThrows(IllegalArgumentException.class, () -> command(1L, 1L, -1L, null, null, null));
    assertThrows(
        NullPointerException.class,
        () -> new ThreadCommand(id(1L), 1L, payload(), null, HASH, null, null, null, CREATED));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ThreadCommand(id(1L), 0L, payload(), id(99L), HASH, null, null, null, CREATED));
    // applied 与 stopRequestId 互斥。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L), 1L, payload(), id(99L), HASH, id(99L), STOP_REQUEST, CANCELLED, CREATED));
    assertThrows(
        NullPointerException.class,
        () -> new ThreadCommand(id(1L), 1L, payload(), id(99L), HASH, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L), 1L, payload(), id(99L), "not-a-hash", null, null, null, CREATED));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L), 1L, payload(), id(99L), "A".repeat(64), null, null, null, CREATED));
  }

  @Test
  void markAppliedTransitionsQueuedToAppliedWithAppliedTurnStart() {
    ThreadCommand queued = command(1L, 1L, 1L, null, null, null);
    ThreadCommand applied = queued.markApplied(id(99));
    assertEquals(ThreadCommandState.APPLIED, applied.state());
    assertEquals(id(99), applied.appliedEntryId());
    assertNull(applied.stopRequestId());
    assertNull(applied.cancelledAt());
    // identity 不变
    assertEquals(queued.threadId(), applied.threadId());
    assertEquals(queued.sequence(), applied.sequence());
    assertEquals(queued.type(), applied.type());
    assertNull(applied.payload());
    assertEquals(queued.idempotencyKey(), applied.idempotencyKey());
    assertEquals(queued.requestHash(), applied.requestHash());
    assertEquals(queued.createdAt(), applied.createdAt());
    assertEquals(id(7L), applied.submittedBy());
  }

  @Test
  void cancelTransitionsQueuedToCancelledWithCancelReceipt() {
    ThreadCommand queued = command(1L, 1L, 1L, null, null, null);
    ThreadCommand cancelled = queued.cancel(STOP_REQUEST, CANCELLED);
    assertEquals(ThreadCommandState.CANCELLED, cancelled.state());
    assertEquals(STOP_REQUEST, cancelled.stopRequestId());
    assertEquals(CANCELLED, cancelled.cancelledAt());
    assertNull(cancelled.appliedEntryId());
    assertEquals(queued.payload(), cancelled.payload());
    assertEquals(id(7L), cancelled.submittedBy());
  }

  @Test
  void payloadPresenceMatchesStateAndPayloadTypeMatchesCommandType() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L),
                1L,
                ThreadCommandType.SET_EXECUTION,
                payload(),
                id(99L),
                HASH,
                id(88),
                null,
                null,
                CREATED,
                id(7L)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L),
                1L,
                ThreadCommandType.SET_EXECUTION,
                null,
                id(99L),
                HASH,
                null,
                null,
                null,
                CREATED,
                id(7L)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L),
                1L,
                ThreadCommandType.SET_EXECUTION,
                null,
                id(99L),
                HASH,
                null,
                STOP_REQUEST,
                CANCELLED,
                CREATED,
                id(7L)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                id(1L),
                1L,
                ThreadCommandType.CUSTOM_MESSAGE,
                payload(),
                id(99L),
                HASH,
                null,
                null,
                null,
                CREATED,
                id(7L)));
  }

  @Test
  void terminalCommandsRejectFurtherTransitions() {
    ThreadCommand applied = command(1L, 1L, 1L, id(99), null, null);
    ThreadCommand cancelled = command(2L, 1L, 2L, null, STOP_REQUEST, CANCELLED);
    assertThrows(IllegalStateException.class, () -> applied.markApplied(id(100)));
    assertThrows(IllegalStateException.class, () -> applied.cancel(STOP_REQUEST, CANCELLED));
    assertThrows(IllegalStateException.class, () -> cancelled.markApplied(id(100)));
    assertThrows(
        IllegalStateException.class,
        () -> cancelled.cancel(STOP_REQUEST, CANCELLED.plusSeconds(1)));
  }

  @Test
  void markAppliedRejectsNullTurnStart() {
    ThreadCommand queued = command(1L, 1L, 1L, null, null, null);
    assertThrows(NullPointerException.class, () -> queued.markApplied(null));
    assertThrows(NullPointerException.class, () -> queued.cancel(null, CANCELLED));
    assertThrows(NullPointerException.class, () -> queued.cancel(STOP_REQUEST, null));
  }

  /** 构造 QUEUED/APPLIED/CANCELLED 之一的 ThreadCommand；cancel 必须以 (stopRequestId, cancelledAt) 成对出现。 */
  private static ThreadCommand command(
      long id,
      long threadId,
      long sequence,
      UUID appliedEntryId,
      UUID stopRequestId,
      Instant cancelledAt) {
    if (appliedEntryId != null) {
      return new ThreadCommand(
          id(threadId),
          sequence,
          ThreadCommandType.SET_EXECUTION,
          null,
          id(id),
          HASH,
          appliedEntryId,
          stopRequestId,
          cancelledAt,
          CREATED,
          id(7L));
    }
    return new ThreadCommand(
        id(threadId),
        sequence,
        payload(),
        id(id),
        HASH,
        appliedEntryId,
        stopRequestId,
        cancelledAt,
        CREATED,
        id(7L));
  }

  private static final String HASH = ThreadCommandPayloadJsonCodec.requestHash(payload());

  private static ThreadCommandPayload payload() {
    return new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}"));
  }
}
