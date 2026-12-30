package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces.RebuildScope;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
class WorkspaceRebuildOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ObjectMapper json;

  private record Pending(UUID token, long issued) {}

  // Node-local challenges fail closed after process loss or routing changes. They confer no access.
  private final LinkedHashMap<RebuildScope, Pending> pending = new LinkedHashMap<>();
  private static final long TTL = Duration.ofMinutes(5).toNanos();

  WorkspaceRebuildOperation(ChatSpaceWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.rebuild";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    var command = WorkspaceOperationArgs.rebuild(args);
    if (command == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (!workspaces.validExecutionScope(execution, executionId)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Runnable authorize = () -> workspaces.requireExecutionScope(execution, executionId);
    if (command.confirmation() == null) {
      var scope =
          workspaces.preview(execution.actor(), execution.space(), command.thread(), authorize);
      return ExecutionOperations.success(
          json,
          Map.of(
              "confirmation",
              issue(scope),
              "threadId",
              command.thread().toString(),
              "sessionId",
              scope.target().sessionId().toString(),
              "environmentId",
              scope.target().environmentId().toString(),
              "cwd",
              scope.target().cwd(),
              "threads",
              scope.roots().stream().map(Object::toString).toList()));
    }
    var confirmed = new AtomicBoolean();
    try {
      var result =
          workspaces.rebuild(
              execution.actor(),
              execution.space(),
              command.thread(),
              authorize,
              scope -> {
                consume(scope, command.confirmation());
                confirmed.set(true);
              });
      return ExecutionOperations.success(json, result);
    } catch (DomainException failure) {
      // The host may have rebuilt before a failure or the final authorization check.
      if (confirmed.get()) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
      }
      throw failure;
    }
  }

  private synchronized UUID issue(RebuildScope scope) {
    long now = System.nanoTime();
    pending.values().removeIf(item -> now - item.issued() >= TTL);
    pending.remove(scope);
    if (pending.size() >= 1024) {
      pending.pollFirstEntry();
    }
    var item = new Pending(UUID.randomUUID(), now);
    pending.put(scope, item);
    return item.token();
  }

  private synchronized void consume(RebuildScope scope, UUID token) {
    var item = pending.get(scope);
    if (item == null || !item.token().equals(token) || System.nanoTime() - item.issued() >= TTL) {
      throw DomainException.conflict(
          "WORKSPACE_CONFIRMATION_REQUIRED", "Preview and confirm the current rebuild scope");
    }
    pending.remove(scope);
  }
}
