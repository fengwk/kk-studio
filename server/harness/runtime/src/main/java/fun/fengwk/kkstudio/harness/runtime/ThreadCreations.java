package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.Names;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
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
      boolean yoloEnabled,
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
            yoloEnabled ? Objects.requireNonNull(submittedBy, "submittedBy") : null,
            kind,
            constraints,
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    NewThreadCommand prepared = prepareSingle(preflight, session, command);
    ThreadInputs.accept(
        tx,
        thread,
        prepared.payload(),
        prepared.idempotencyKey(),
        prepared.requestHash(),
        submittedBy,
        false,
        now);
    return tx.threads().find(threadId).orElseThrow();
  }

  /** Creates a ticketed COMPACTION branch sharing its owner's Session and closed-cut prefix. */
  static ThreadState createSameSessionBranchWithThread(
      HarnessStore.Transaction tx,
      SpawnRequest request,
      String creationRequestHash,
      AcceptancePreflight preflight,
      boolean userRequestedCompaction,
      DriverRegistry driverRegistry) {
    SpawnRequest.SameSessionBranch branch = request.sameSessionBranch();
    ThreadState parent =
        tx.threads()
            .find(request.parentThreadId())
            .orElseThrow(() -> new IllegalArgumentException("join parent does not exist"));
    if (parent.kind() == ThreadKind.COMPACTION) {
      throw new IllegalArgumentException("COMPACTION threads cannot spawn children");
    }
    if (parent.executionControl().isStopped()
        && !(userRequestedCompaction
            && ExecutionActivity.read(tx, parent, driverRegistry).converged())) {
      throw new IllegalArgumentException("join parent is stopped");
    }
    if (!parent.sessionId().equals(request.sessionId())) {
      throw new IllegalArgumentException("same-session branch must reuse its owner's Session");
    }
    if (tx.threads().listChildren(parent.id()).stream()
        .filter(child -> child.kind() == ThreadKind.COMPACTION)
        .anyMatch(
            child ->
                tx.joins().loadIncomplete(child.id()).stream()
                    .anyMatch(join -> join.delivery() == JoinDelivery.SETTLE_OWNER_TURN))) {
      throw new IllegalArgumentException("a compaction branch is already active for this Thread");
    }
    Entry cutEntry =
        tx.entries()
            .find(branch.startEntryId())
            .orElseThrow(() -> new IllegalArgumentException("compaction cut entry does not exist"));
    if (!cutEntry.sessionId().equals(request.sessionId())) {
      throw new IllegalArgumentException("compaction cut entry belongs to a different Session");
    }
    requireLegalForkBoundary(cutEntry);
    boolean cutOnParentPath =
        tx.entries().loadPath(parent.headEntryId()).entries().stream()
            .anyMatch(entry -> entry.id().equals(branch.startEntryId()));
    if (!cutOnParentPath) {
      throw new IllegalArgumentException("compaction cut entry is not on the owner's current path");
    }
    Instant now = tx.now();
    UUID settingsEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                settingsEntryId,
                request.sessionId(),
                branch.startEntryId(),
                new SettingsPayload(request.settings(), request.threadId()),
                now));
    ThreadState thread =
        new ThreadState(
            request.threadId(),
            request.sessionId(),
            parent.id(),
            settingsEntryId,
            creationRequestHash,
            "Compaction",
            parent.rootThreadId(),
            null,
            ThreadKind.COMPACTION,
            request.constraints().merge(parent.constraints()),
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    NewThreadCommand prepared =
        prepareSingle(preflight, session(tx, thread), request.commands().getFirst());
    ThreadInputs.accept(
        tx,
        thread,
        prepared.payload(),
        prepared.idempotencyKey(),
        prepared.requestHash(),
        null,
        false,
        now);
    return tx.threads().find(request.threadId()).orElseThrow();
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

  /** Derives the initial Session name from the trailing user-like command's first nonblank text. */
  static String initialSessionName(NewThreadCommand command, UUID sessionId) {
    AgentMessage message = userMessage(command);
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

  static NewThreadCommand prepareSingle(
      AcceptancePreflight preflight, Session session, NewThreadCommand command) {
    List<NewThreadCommand> prepared = preflight.prepare(session, List.of(command), List.of());
    if (prepared == null
        || prepared.size() != 1
        || prepared.getFirst() == null
        || !prepared.getFirst().idempotencyKey().equals(command.idempotencyKey())
        || !prepared.getFirst().requestHash().equals(command.requestHash())) {
      throw new IllegalStateException(
          "command preflight must preserve the single command identity and hash");
    }
    return prepared.getFirst();
  }

  private static Session session(HarnessStore.Transaction tx, ThreadState thread) {
    return tx.sessions().find(thread.sessionId()).orElseThrow();
  }

  /** Requires a closed ROOT or TURN_END fork boundary. */
  private static void requireLegalForkBoundary(Entry startEntry) {
    if (startEntry.payload().type().isRoot() || startEntry.payload() instanceof TurnEndPayload) {
      return;
    }
    throw DomainException.validation(
        "startEntry", "start entry " + startEntry.id() + " is not a legal fork boundary");
  }

  private static AgentMessage userMessage(NewThreadCommand command) {
    if (command.payload() instanceof UserMessageCommandPayload payload) {
      return payload.message();
    }
    return ((CustomMessageCommandPayload) command.payload()).message();
  }
}
