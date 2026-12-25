package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Creates execution roots, ticketed same-session branches, and idle history branches/forks.
 *
 * <p>Each method runs inside the caller's transaction. The caller is responsible for acquiring the
 * required locks before invoking transaction-scoped creation methods.
 */
final class ThreadCreations {

  private ThreadCreations() {}

  static ThreadState insertIdleRoot(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      UUID headId,
      String name,
      String hash,
      UUID yoloEnabledBy,
      Instant now) {
    ThreadState thread =
        new ThreadState(
            threadId,
            sessionId,
            null,
            headId,
            hash,
            name,
            threadId,
            yoloEnabledBy,
            ThreadKind.USER,
            null,
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    return thread;
  }

  static ThreadState lockAndReplayIdleRoot(
      HarnessStore.Transaction tx, UUID sourceId, UUID targetId, UUID sessionId, String hash) {
    Stream.of(sourceId, targetId, sessionId)
        .distinct()
        .sorted(UuidOrder.COMPARATOR)
        .forEach(tx.threads()::lockTree);
    ThreadState existing = tx.threads().find(targetId).orElse(null);
    if (existing == null) {
      return null;
    }
    if (!existing.creationRequestHash().equals(hash) || !sessionId.equals(existing.sessionId())) {
      throw idleRootIdReused();
    }
    tx.sessions().lockForKeyShare(existing.sessionId()).orElseThrow();
    return tx.threads().lock(targetId).orElseThrow();
  }

  static DomainException idleRootIdReused() {
    return DomainException.conflict(
        HarnessConflictReason.THREAD_ID_REUSED.name(), "thread or fork session id already exists");
  }

  static ThreadState lockIdleSource(HarnessStore.Transaction tx, UUID sourceId) {
    ThreadState source =
        tx.threads()
            .find(sourceId)
            .filter(t -> t.parentThreadId() == null && t.kind() == ThreadKind.USER)
            .orElseThrow(
                () -> DomainException.notFound("thread", "public source thread does not exist"));
    tx.sessions().lockForUpdate(source.sessionId()).orElseThrow();
    return source;
  }

  static Entry requireTurnEndCut(HarnessStore.Transaction tx, ThreadState source, UUID cutId) {
    return tx.entries()
        .find(cutId)
        .filter(
            cut ->
                cut.sessionId().equals(source.sessionId())
                    && cut.payload() instanceof TurnEndPayload)
        .filter(cut -> tx.entries().isAncestor(source.headEntryId(), cut.id()))
        .orElseThrow(
            () ->
                DomainException.conflict(
                    HarnessConflictReason.INVALID_TURN_END.name(),
                    "entry is not a turn end on the source path"));
  }
}
