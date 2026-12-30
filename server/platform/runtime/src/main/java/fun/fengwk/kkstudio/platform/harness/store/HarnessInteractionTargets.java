package fun.fengwk.kkstudio.platform.harness.store;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;

import java.util.stream.Stream;

/** Engine adapter for resolving and guarding the concrete coordinates of an interaction. */
@Component
public class HarnessInteractionTargets {
  private final HarnessStore store;
  private final HarnessRuntime runtime;

  public HarnessInteractionTargets(HarnessStore store, HarnessRuntime runtime) {
    this.store = store;
    this.runtime = runtime;
  }

  public record Source(Long thread, ActiveExecution active) {}

  public record Target(Long thread, Long anchor, @Nullable Long localRun, TurnIdentity turn) {}

  public Source requireSource(Execution expected, Long executionId) {
    return store.readSnapshot(tx -> requireSource(tx, expected, executionId));
  }

  public @Nullable Target invocation(Long root, Long interaction) {
    return store.readSnapshot(
        tx -> {
          var invocation = tx.tools().find(interaction).orElse(null);
          if (invocation == null) {
            return null;
          }
          var target =
              targetAt(tx, root, invocation.threadId(), invocation.turnStartEntryId(), null);
          if (target == null) {
            throw HarnessVisibility.notFound();
          }
          return target;
        });
  }

  public @Nullable Target local(Long root, Long threadId, Long launchId, Long runId) {
    return store.readSnapshot(tx -> targetAt(tx, root, threadId, launchId, runId));
  }

  public @Nullable Target materializedAnswer(Long root, Long interaction) {
    return store.readSnapshot(
        tx -> {
          // Builtin input receipts outlive the invocation row. Only consider sessions in this root.
          for (var session :
              tx.threads().listByRoot(root).stream()
                  .map(ThreadState::sessionId)
                  .distinct()
                  .toList()) {
            var result =
                tx.entries().findToolResultByInvocationId(session, interaction).orElse(null);
            if (result == null
                || !(result.payload() instanceof MessagePayload message)
                || message.toolResultMetadata() == null
                || message.toolResultMetadata().inputReceipt() == null) {
              continue;
            }
            var start =
                tx.entries()
                    .loadCurrent(message.toolResultMetadata().assistantEntryId())
                    .openTurnStart()
                    .orElse(null);
            if (start != null && start.payload() instanceof TurnStartPayload turn) {
              var target = targetAt(tx, root, turn.ownerThreadId(), start.id(), null);
              if (target != null) {
                return target;
              }
            }
          }
          return null;
        });
  }

  /** Caller holds the product grants. The locks remain held through the interaction's commit. */
  @Transactional(propagation = Propagation.MANDATORY, isolation = Isolation.READ_COMMITTED)
  public void lock(Execution execution, Long executionId, Long root, Source source, Target target) {
    store.transaction(
        tx -> {
          Stream.of(execution.rootThread(), root)
              .distinct()
              .sorted()
              .forEach(tx.threads()::lockTree);
          Stream.of(execution.rootThread(), root, source.thread(), target.thread())
              .distinct()
              .sorted()
              .forEach(id -> tx.threads().lock(id).orElseThrow(HarnessVisibility::notFound));
          if (!source.equals(requireSource(tx, execution, executionId))) {
            throw HarnessVisibility.notFound();
          }
          requireRoot(tx, root);
          if (!target.equals(
              targetAt(tx, root, target.thread(), target.anchor(), target.localRun()))) {
            throw HarnessVisibility.notFound();
          }
          return null;
        });
  }

  private Source requireSource(HarnessStore.Transaction tx, Execution expected, Long executionId) {
    var active =
        runtime.findActiveExecution(tx, executionId).orElseThrow(HarnessVisibility::notFound);
    var turn = active.turn();
    var placement = turn.placement();
    if (!turn.actorId().equals(expected.actor())
        || !turn.controlId().equals(expected.controlId())
        || !turn.spaceId().equals(expected.space())
        || !turn.agent().agentId().equals(expected.agent())
        || !active.sessionId().equals(expected.session())
        || !active.rootThreadId().equals(expected.rootThread())
        || !active.environmentId().value().equals(expected.environment())
        || placement == null
        || !placement.environmentId().equals(expected.environment())
        || !placement.cwd().equals(expected.cwd())
        || !requireRoot(tx, expected.rootThread()).sessionId().equals(expected.rootSession())) {
      throw HarnessVisibility.notFound();
    }
    var exit = tx.exits().find(executionId).orElseThrow(HarnessVisibility::notFound);
    return new Source(exit.threadId(), active);
  }

  private static @Nullable Target targetAt(
      HarnessStore.Transaction tx, Long root, Long threadId, Long anchorId, @Nullable Long runId) {
    var thread = tx.threads().find(threadId).orElse(null);
    Entry anchor = tx.entries().find(anchorId).orElse(null);
    if (thread == null
        || !thread.rootThreadId().equals(root)
        || anchor == null
        || !anchor.sessionId().equals(thread.sessionId())
        || !(anchor.payload() instanceof HistoryStartPayload start)
        || (runId == null && !(start instanceof TurnStartPayload))
        || (runId != null && !(start instanceof NativeLaunchPayload))
        || !start.ownerThreadId().equals(threadId)
        || start.identity() == null) {
      return null;
    }
    return new Target(threadId, anchorId, runId, start.identity());
  }

  private static ThreadState requireRoot(HarnessStore.Transaction tx, Long root) {
    return tx.threads()
        .find(root)
        .filter(
            thread ->
                thread.kind() == ThreadKind.USER
                    && thread.parentThreadId() == null
                    && root.equals(thread.rootThreadId()))
        .orElseThrow(HarnessVisibility::notFound);
  }
}
