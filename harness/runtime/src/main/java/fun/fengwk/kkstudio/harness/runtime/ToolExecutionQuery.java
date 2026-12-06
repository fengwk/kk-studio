package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.ActiveToolExecution;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Optional;
import java.util.UUID;

final class ToolExecutionQuery {
  private ToolExecutionQuery() {}

  static Optional<ActiveToolExecution> find(HarnessStore.Transaction tx, UUID executionId) {
    var remote = tx.exits().find(executionId).orElse(null);
    if (remote == null
        || remote.kind() != ExecutionExitKind.REMOTE
        || remote.state() != ExecutionExitState.UNCONFIRMED
        || remote.accessRevokedAt() != null) {
      return Optional.empty();
    }
    var parent = tx.exits().find(remote.parentExecutionId()).orElse(null);
    if (parent == null
        || parent.kind() != ExecutionExitKind.TOOL
        || parent.state() != ExecutionExitState.UNCONFIRMED
        || parent.accessRevokedAt() != null) {
      return Optional.empty();
    }
    var tool = tx.tools().find(remote.invocationId()).orElse(null);
    if (tool == null
        || tool.status() != ToolInvocationStatus.RUNNING
        || tool.attempt() != remote.attempt()
        || !tool.threadId().equals(remote.threadId())
        || !"shell".equals(tool.call().toolName())
        || !remote.environmentId().equals(tool.requiredEnvironmentId())) {
      return Optional.empty();
    }
    var thread = tx.threads().find(tool.threadId()).orElse(null);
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
    return tx.entries()
        .loadCurrent(thread.headEntryId())
        .openTurnStart()
        .filter(entry -> entry.id().equals(tool.turnStartEntryId()))
        .flatMap(
            entry -> {
              if (entry.payload() instanceof TurnStartPayload start
                  && start.ownerThreadId().equals(thread.id())
                  && start.identity() != null) {
                return Optional.of(
                    new ActiveToolExecution(
                        start.identity(),
                        thread.sessionId(),
                        thread.rootThreadId(),
                        remote.environmentId()));
              }
              return Optional.empty();
            });
  }
}
