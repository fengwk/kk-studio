package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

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
    boolean local = source.kind() == ExecutionExitKind.LOCAL_TURN;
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
        || !root.id().equals(root.rootThreadId())
        || !root.sessionId().equals(thread.sessionId())
        || root.executionControl().isStopped()) {
      return Optional.empty();
    }
    if (local) {
      var state = tx.entries().loadCurrent(thread.headEntryId());
      var driver = drivers.of(state.baseSettings());
      return driver
          .liveExecution(DriverCommits.storageOf(tx, driver.id()), thread)
          .filter(execution -> execution.executionId().equals(executionId))
          .flatMap(execution -> tx.entries().find(execution.turnStartEntryId()))
          .filter(
              entry ->
                  entry.payload() instanceof TurnStartPayload start
                      && start.ownerThreadId().equals(thread.id())
                      && start.identity() != null)
          .map(
              entry ->
                  new ActiveExecution(
                      ((TurnStartPayload) entry.payload()).identity(),
                      thread.sessionId(),
                      root.id(),
                      source.environmentId()));
    }
    if (job) {
      return tx.entries()
          .find(startId)
          .filter(
              entry ->
                  entry.payload() instanceof TurnStartPayload start
                      && start.ownerThreadId().equals(thread.id())
                      && start.identity() != null)
          .map(
              entry ->
                  new ActiveExecution(
                      ((TurnStartPayload) entry.payload()).identity(),
                      thread.sessionId(),
                      root.id(),
                      source.environmentId()));
    }
    // REMOTE + TOOL is a foreground shell; background jobs have their own source kind.
    return tx.entries()
        .loadCurrent(thread.headEntryId())
        .openTurnStart()
        .filter(entry -> entry.id().equals(startId))
        .flatMap(
            entry -> {
              if (entry.payload() instanceof TurnStartPayload start
                  && start.ownerThreadId().equals(thread.id())
                  && start.identity() != null) {
                return Optional.of(
                    new ActiveExecution(
                        start.identity(), thread.sessionId(), root.id(), source.environmentId()));
              }
              return Optional.empty();
            });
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
        || !"shell".equals(tool.call().toolName())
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
