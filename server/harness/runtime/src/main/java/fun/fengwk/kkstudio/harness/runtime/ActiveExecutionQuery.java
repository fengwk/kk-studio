package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Resolves a live host command source; current product permissions are checked by the caller. */
public final class ActiveExecutionQuery {
  private ActiveExecutionQuery() {}

  public static Optional<ActiveExecution> find(
      HarnessStore.Transaction tx, UUID executionId, DriverRegistry drivers) {
    var source = tx.exits().find(executionId).orElse(null);
    if (!live(source)) {
      return Optional.empty();
    }
    boolean local = source.kind() == ExecutionExitKind.LOCAL_EXECUTION;
    boolean job = source.kind() == ExecutionExitKind.JOB;
    UUID startId =
        local ? source.turnStartEntryId() : job ? jobStart(tx, source) : shellStart(tx, source);
    if (startId == null) {
      return Optional.empty();
    }
    var thread = tx.threads().find(source.threadId()).orElse(null);
    if (thread == null || thread.executionControl().isStopped()) {
      return Optional.empty();
    }
    var root = tx.threads().find(thread.rootThreadId()).orElse(null);
    if (root == null
        || root.kind() != ThreadKind.USER
        || root.parentThreadId() != null
        || !root.id().equals(root.rootThreadId())
        || root.executionControl().isStopped()) {
      return Optional.empty();
    }
    var startEntry = tx.entries().find(startId).orElse(null);
    if (startEntry == null
        || !startEntry.sessionId().equals(thread.sessionId())
        || !(startEntry.payload() instanceof HistoryStartPayload start)
        || !start.ownerThreadId().equals(thread.id())
        || start.identity() == null
        || !belongsToRoot(tx, thread, root)) {
      return Optional.empty();
    }
    if (local) {
      var driver = drivers.of(start.identity());
      return driver
          .liveExecution(DriverCommits.storageOf(tx, driver.id()), thread)
          .filter(execution -> execution.executionId().equals(executionId))
          .filter(execution -> execution.turnStartEntryId().equals(startId))
          .map(
              execution ->
                  new ActiveExecution(
                      start.identity(), thread.sessionId(), root.id(), source.environmentId()));
    }
    if (job) {
      return Optional.of(
          new ActiveExecution(
              start.identity(), thread.sessionId(), root.id(), source.environmentId()));
    }
    // REMOTE + TOOL is a foreground shell; it requires its start entry to be the current open turn.
    return tx.entries()
        .loadCurrent(thread.headEntryId())
        .openTurnStart()
        .filter(entry -> entry.id().equals(startId))
        .filter(entry -> entry.payload() instanceof TurnStartPayload)
        .map(
            entry ->
                new ActiveExecution(
                    ((TurnStartPayload) entry.payload()).identity(),
                    thread.sessionId(),
                    root.id(),
                    source.environmentId()));
  }

  private static boolean belongsToRoot(
      HarnessStore.Transaction tx, ThreadState thread, ThreadState root) {
    if (thread.id().equals(root.id())) {
      return thread.sessionId().equals(root.sessionId());
    }
    List<UUID> ids = tx.threads().findAncestorChain(thread.id());
    if (ids.size() < 2 || !ids.getFirst().equals(thread.id()) || !ids.getLast().equals(root.id())) {
      return false;
    }
    List<ThreadState> chain = new ArrayList<>(ids.size());
    chain.add(thread);
    for (int i = 1; i < ids.size(); i++) {
      ThreadState node =
          ids.get(i).equals(root.id()) ? root : tx.threads().find(ids.get(i)).orElse(null);
      if (node == null) {
        return false;
      }
      chain.add(node);
    }
    for (int i = 0; i < chain.size() - 1; i++) {
      ThreadState node = chain.get(i);
      ThreadState parent = chain.get(i + 1);
      if (node.kind() == ThreadKind.USER
          || !root.id().equals(node.rootThreadId())
          || !parent.id().equals(node.parentThreadId())) {
        return false;
      }
      if (!node.sessionId().equals(parent.sessionId()) && node.kind() != ThreadKind.SUBAGENT) {
        return false;
      }
    }
    return true;
  }

  private static UUID jobStart(HarnessStore.Transaction tx, ExecutionExitFact source) {
    return tx.shellJobs()
        .find(source.executionId())
        .filter(
            job ->
                !job.status().terminal()
                    && job.cancelReason() == null
                    && job.threadId().equals(source.threadId())
                    && job.environmentId().equals(source.environmentId()))
        .map(job -> job.turnStartEntryId())
        .orElse(null);
  }

  private static UUID shellStart(HarnessStore.Transaction tx, ExecutionExitFact source) {
    if (source.kind() != ExecutionExitKind.REMOTE) {
      return null;
    }
    var parent = tx.exits().find(source.parentExecutionId()).orElse(null);
    if (!live(parent) || parent.kind() != ExecutionExitKind.TOOL) {
      return null;
    }
    var tool = tx.tools().find(source.invocationId()).orElse(null);
    if (tool == null
        || tool.status() != ToolInvocationStatus.RUNNING
        || tool.attempt() != source.attempt()
        || !tool.threadId().equals(source.threadId())
        || !BuiltinTools.SHELL.equals(tool.call().toolName())
        || !source.environmentId().equals(tool.requiredEnvironmentId())) {
      return null;
    }
    return tool.turnStartEntryId();
  }

  private static boolean live(ExecutionExitFact fact) {
    return fact != null
        && fact.state() == ExecutionExitState.UNCONFIRMED
        && fact.accessRevokedAt() == null;
  }
}
