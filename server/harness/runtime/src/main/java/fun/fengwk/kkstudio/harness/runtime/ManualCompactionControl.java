package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionChildSpawn;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionHistory;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionPlanner;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCapabilities.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Plans from a consistent advisory snapshot or under the target execution tree lock. */
final class ManualCompactionControl {
  private final HarnessStore store;
  private final DriverRegistry driverRegistry;
  private final CompactionConfigProvider configuration;

  ManualCompactionControl(
      HarnessStore store, DriverRegistry driverRegistry, CompactionConfigProvider configuration) {
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
    this.configuration = Objects.requireNonNull(configuration, "configuration");
  }

  static Optional<UUID> priorAgent(EntryPath path, UUID threadId) {
    return path.entries().reversed().stream()
        .map(Entry::payload)
        .filter(TurnStartPayload.class::isInstance)
        .map(TurnStartPayload.class::cast)
        .filter(start -> threadId.equals(start.ownerThreadId()) && start.identity() != null)
        .filter(
            start ->
                start.reason() == TurnStartReason.INPUT
                    || start.reason() == TurnStartReason.CONTINUATION)
        .map(start -> start.identity().agent().agentId())
        .findFirst();
  }

  /** Checks the request before any preparation; the write still replans under the tree lock. */
  void checkStart(UUID threadId, UUID expectedHead, TurnIdentity.AgentSnapshot agent) {
    store.transaction(
        tx -> {
          ThreadState thread = findThread(tx, threadId);
          requireHead(thread, expectedHead);
          requireAgent(thread, tx.entries().loadPath(thread.headEntryId()), agent.agentId());
          return null;
        });
  }

  ManualCompactionAvailability availability(CompactThreadCommand command) {
    return store.readSnapshot(
        tx ->
            switch (plan(tx, command, findThread(tx, command.threadId()))) {
              case Disabled rejected -> ManualCompactionAvailability.disabled(rejected.reason());
              case Candidate candidate -> candidate.mode() == ManualCompaction.IDLE_NATIVE
                  ? candidate
                      .driver()
                      .nativeCompactionAvailability(
                          candidate.intent(),
                          candidate.thread(),
                          candidate.path(),
                          DriverCommits.storageOf(tx, candidate.driver().id()))
                  : ManualCompactionAvailability.enabled();
            });
  }

  CompactThreadResult compactThread(CompactThreadCommand command) {
    return store.transaction(
        tx ->
            switch (plan(tx, command, lockThread(tx, command.threadId()))) {
              case Disabled rejected -> throw conflict(
                  HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE, rejected.reason().name());
              case Candidate candidate -> resolveAndCommit(tx, candidate);
            });
  }

  private Decision plan(
      HarnessStore.Transaction tx, CompactThreadCommand command, ThreadState thread) {
    EntryPath path = tx.entries().loadPath(thread.headEntryId());
    if (command instanceof CompactThreadCommand.Active active) {
      TurnIdentity current =
          TurnAdmission.requireActor(tx, thread, active.turnId(), active.actorId());
      if (!current.equals(active.authorizedTarget())) {
        throw conflict(HarnessConflictReason.TURN_TARGET_INACTIVE, "turn target changed");
      }
      return new Disabled(DisabledReason.EXECUTION_UNSUPPORTED);
    }
    var idle = (CompactThreadCommand.Idle) command;
    requireHead(thread, idle.expectedHeadEntryId());
    boolean stopped = thread.executionControl().isStopped();
    if (tx.threads().listByRoot(thread.rootThreadId()).stream()
            .anyMatch(node -> ExecutionExitLedger.hasUnconfirmed(tx, node.id()))
        || !AcceptCommandsValidation.resumeConverged(tx, thread)) {
      return new Disabled(stopped ? DisabledReason.THREAD_STOPPED : DisabledReason.THREAD_BUSY);
    }
    if (TurnAdmission.busyAtHead(thread, EntryCurrentState.from(path))
        || !tx.commands().listQueued(thread.id()).isEmpty()
        || (!stopped && ThreadInputDemand.hasUnconsumedNotification(tx, thread))
        || !thread.constraints().allowAutoCompaction()) {
      return new Disabled(DisabledReason.THREAD_BUSY);
    }
    requireAgent(thread, path, idle.agent().agentId());
    AgentDriver driver = driverRegistry.of(idle.agent().driverId());
    ManualCompaction mode = driver.capabilities().manualCompaction();
    if (unavailableMode(thread, mode)) {
      return new Disabled(DisabledReason.EXECUTION_UNSUPPORTED);
    }
    CompactionPreparation preparation = null;
    CompactionStart compaction;
    if (mode == ManualCompaction.IDLE_SUMMARY) {
      CompactionHistory.ClosedTurn closed = CompactionHistory.latestClosedTurn(path);
      while (closed != null) {
        var start = (TurnStartPayload) closed.start().payload();
        if (!thread.id().equals(start.ownerThreadId())) {
          return new Disabled(DisabledReason.OWNERSHIP_BARRIER);
        }
        if (start.contextWindow() != null) {
          preparation =
              new CompactionPlanner(configuration.compactionConfig())
                  .prepare(path, CompactionTrigger.USER_REQUEST, start.contextWindow())
                  .orElse(null);
          if (preparation == null) {
            return new Disabled(DisabledReason.NOTHING_TO_COMPACT);
          }
          break;
        }
        closed = CompactionHistory.previousClosedTurn(path, closed);
      }
      if (preparation == null) {
        return new Disabled(DisabledReason.NO_RESOLVED_CONTEXT);
      }
      compaction = preparation.pendingStart();
    } else {
      compaction = CompactionStart.nativeRequest();
    }
    return new Candidate(thread, path, idle, driver, mode, preparation, compaction);
  }

  private CompactThreadResult resolveAndCommit(HarnessStore.Transaction tx, Candidate plan) {
    ThreadState thread = plan.thread();
    var idle = plan.intent();
    var identity =
        new TurnIdentity(
            tx.nextId(),
            idle.actorId(),
            idle.agent(),
            idle.placement(),
            idle.authorizationSource(),
            thread.headEntryId(),
            tx.freezeAuthorizationEpoch());
    Entry candidate =
        new Entry(
            tx.nextId(),
            thread.sessionId(),
            thread.headEntryId(),
            TurnStartPayload.execution(
                TurnStartReason.COMPACTION,
                identity.agent().settings(),
                thread.id(),
                plan.compaction(),
                identity),
            tx.now());
    var entries = new ArrayList<>(plan.path().entries());
    entries.add(candidate);
    TurnResolution resolution =
        plan.driver()
            .resolveTurn(
                ExecutionRootSession.resolve(tx, thread),
                thread,
                new EntryPath(entries),
                plan.preparation(),
                DriverCommits.storageOf(tx, plan.driver().id()));
    if (resolution instanceof TurnResolution.Rejected) {
      throw conflict(
          HarnessConflictReason.MANUAL_COMPACTION_UNAVAILABLE,
          DisabledReason.EXECUTION_REJECTED.name());
    }
    if ((plan.mode() == ManualCompaction.IDLE_SUMMARY
            && !(resolution instanceof TurnResolution.Compaction))
        || (plan.mode() == ManualCompaction.IDLE_NATIVE
            && !(resolution instanceof TurnResolution.Accepted))) {
      throw new IllegalStateException("Driver returned an invalid resolution for " + plan.mode());
    }
    return commit(tx, plan, candidate, resolution);
  }

  private CompactThreadResult commit(
      HarnessStore.Transaction tx, Candidate plan, Entry entry, TurnResolution resolution) {
    ThreadState thread = plan.thread();
    TurnStartPayload start = (TurnStartPayload) entry.payload();
    CompactionStart compaction = start.compaction();
    TurnResolution.Accepted accepted = null;
    Integer contextWindow;
    Integer maxOutputTokens;
    if (resolution instanceof TurnResolution.Compaction summary) {
      var resolved = summary.resolution();
      compaction =
          CompactionChildSpawn.start(
              tx, thread, resolved, plan.preparation(), driverRegistry, start.identity());
      contextWindow = resolved.contextWindow();
      maxOutputTokens = resolved.maxOutputTokens();
    } else {
      accepted = (TurnResolution.Accepted) resolution;
      if (accepted.systemChange() != null || accepted.injectedContext() != null) {
        throw new IllegalStateException(
            "Native compaction cannot replace the conversation context");
      }
      contextWindow = accepted.contextWindow();
      maxOutputTokens = accepted.maxOutputTokens();
    }
    tx.entries()
        .insert(
            new Entry(
                entry.id(),
                entry.sessionId(),
                entry.parentEntryId(),
                new TurnStartPayload(
                    start.reason(),
                    start.settings(),
                    start.ownerThreadId(),
                    contextWindow,
                    maxOutputTokens,
                    compaction,
                    null,
                    accepted == null ? null : accepted.capabilities(),
                    start.identity()),
                entry.createdAt()));
    ThreadState updated = thread.advanceHead(entry.id(), entry.createdAt());
    tx.threads().update(updated);
    if (accepted != null) {
      DriverCommits.installAccepted(
          tx, plan.driver(), thread.id(), entry.id(), entry.id(), accepted);
    }
    return new CompactThreadResult(
        updated, start.identity().turnId(), entry.id(), compaction.childThreadId());
  }

  private static boolean unavailableMode(ThreadState thread, ManualCompaction mode) {
    return mode == ManualCompaction.UNSUPPORTED
        || (thread.executionControl().isStopped() && mode == ManualCompaction.IDLE_NATIVE);
  }

  private static void requireHead(ThreadState thread, UUID expectedHead) {
    if (!expectedHead.equals(thread.headEntryId())) {
      throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "thread head no longer matches");
    }
  }

  private static void requireAgent(ThreadState thread, EntryPath path, UUID agentId) {
    if (priorAgent(path, thread.id()).filter(agentId::equals).isEmpty()) {
      throw conflict(HarnessConflictReason.TURN_HEAD_CHANGED, "thread Agent changed");
    }
  }

  private static ThreadState lockThread(HarnessStore.Transaction tx, UUID threadId) {
    ThreadTreeLocks.lockForThread(tx, threadId);
    ThreadState thread = findThread(tx, threadId);
    tx.sessions().lockForKeyShare(thread.sessionId()).orElseThrow();
    return tx.threads().lock(threadId).orElseThrow();
  }

  private static ThreadState findThread(HarnessStore.Transaction tx, UUID threadId) {
    return tx.threads()
        .find(threadId)
        .orElseThrow(
            () -> DomainException.notFound("thread", "thread " + threadId + " does not exist"));
  }

  private static DomainException conflict(HarnessConflictReason reason, String message) {
    return DomainException.conflict(reason.name(), message);
  }

  private sealed interface Decision permits Disabled, Candidate {}

  private record Disabled(DisabledReason reason) implements Decision {}

  private record Candidate(
      ThreadState thread,
      EntryPath path,
      CompactThreadCommand.Idle intent,
      AgentDriver driver,
      ManualCompaction mode,
      CompactionPreparation preparation,
      CompactionStart compaction)
      implements Decision {}
}
