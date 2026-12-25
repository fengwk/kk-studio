package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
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

  /** Creates a Session, ROOT Entry, Thread, and its initial command. */
  static ThreadState createSessionWithThread(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      UUID parentThreadId,
      UUID rootThreadId,
      String threadName,
      BranchSettings rootSettings,
      ThreadKind kind,
      ThreadConstraints constraints,
      String creationRequestHash,
      NewThreadCommand command,
      UUID submittedBy,
      AcceptancePreflight preflight) {
    Instant now = tx.now();
    Session session = new Session(sessionId, initialSessionName(command, sessionId), now);
    tx.sessions().insert(session);
    UUID rootEntryId = tx.nextId();
    tx.entries()
        .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(rootSettings), now));
    ThreadState thread =
        new ThreadState(
            threadId,
            sessionId,
            parentThreadId,
            rootEntryId,
            creationRequestHash,
            threadName,
            rootThreadId,
            null,
            kind,
            constraints,
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    ThreadCommandPayload prepared = prepareInput(preflight, session, command);
    ThreadInputs.accept(
        tx,
        thread,
        prepared,
        command.idempotencyKey(),
        command.requestHash(),
        submittedBy,
        false,
        now);
    return tx.threads().find(threadId).orElseThrow();
  }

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
            ThreadConstraints.NONE,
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

  /** Derives the initial Session name from the user message's first nonblank text. */
  static String initialSessionName(NewThreadCommand command, UUID sessionId) {
    AgentMessage message = ((UserMessageCommandPayload) command.payload()).message();
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof TextMessageContent text) {
        String name = Names.sessionNameFromUserText(text.text());
        if (name != null) {
          return name;
        }
      }
    }
    return Names.defaultSessionName(sessionId);
  }

  static ThreadCommandPayload prepareInput(
      AcceptancePreflight preflight, Session session, NewThreadCommand command) {
    ThreadCommandPayload prepared = preflight.prepare(session, command.payload());
    if (prepared == null) {
      throw new IllegalStateException("command preflight returned null");
    }
    return prepared;
  }
}
