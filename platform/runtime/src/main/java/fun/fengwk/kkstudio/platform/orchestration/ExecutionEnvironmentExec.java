package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authorizes remote Environment exec operations and records their lifecycle in the exit ledger. */
@Component
final class ExecutionEnvironmentExec implements ExecutionOperations.Operation {
  private final HarnessStore store;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final ChatSpaceAccess access;
  private final Clock clock;

  ExecutionEnvironmentExec(
      HarnessStore store,
      RelayGrants grants,
      ObjectMapper json,
      ChatSpaceAccess access,
      Clock clock) {
    this.store = store;
    this.grants = grants;
    this.json = json;
    this.access = access;
    this.clock = clock;
  }

  @Override
  public String name() {
    return "env.exec";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return invalid();
  }

  @Override
  public ExecutionResult execute(
      Execution execution, UUID executionId, List<String> args, String invocationId) {
    if (args.isEmpty()) {
      return invalid();
    }
    return switch (args.getFirst()) {
      case "start" -> start(execution, executionId, args);
      case "status" -> status(execution, executionId, args);
      default -> invalid();
    };
  }

  @Override
  public ExecutionResult receipt(EnvironmentId source, UUID sourceExecutionId, List<String> args) {
    if (args.size() != 2
        || !("exit".equals(args.getFirst()) || "not-started".equals(args.getFirst()))) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    if (operationId == null) {
      return invalid();
    }
    ExecutionExitState state =
        "exit".equals(args.getFirst())
            ? ExecutionExitState.REMOTE_ACKNOWLEDGED
            : ExecutionExitState.NOT_STARTED;
    return confirmReceipt(source, sourceExecutionId, operationId, state)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  private ExecutionResult start(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 4) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID targetId = parseId(args.get(2));
    String workdir = args.get(3);
    if (operationId == null || targetId == null || !absoluteWorkdir(workdir)) {
      return invalid();
    }
    if (targetId.equals(execution.environment())
        || !access.canUseEnv(execution.actor(), targetId, execution.space())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ExecutionExitFact sourceFact =
        registerOperation(executionId, execution.environment(), operationId, targetId);
    if (sourceFact == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ExecScope scope =
        new ExecScope(
            executionId, execution.turnId(), operationId, workdir, false, clock.millis() + 25_000L);
    Issued issued = grants.issueDaemon(executionId, targetId, scope);
    if (issued == null) {
      confirmReceipt(
          EnvironmentId.of(execution.environment()),
          executionId,
          operationId,
          ExecutionExitState.NOT_STARTED);
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    return ExecutionOperations.success(json, ticketResult(issued));
  }

  private ExecutionResult status(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 3) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID targetId = parseId(args.get(2));
    if (operationId == null || targetId == null || targetId.equals(execution.environment())) {
      return invalid();
    }
    boolean registered =
        store.readSnapshot(
            tx ->
                tx.exits()
                    .find(operationId)
                    .filter(
                        fact ->
                            validSibling(tx, fact, executionId, execution.environment(), targetId))
                    .isPresent());
    if (!registered) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ExecScope scope = new ExecScope(executionId, execution.turnId(), operationId, "", true, 0L);
    Issued issued = grants.issueDaemon(executionId, targetId, scope);
    return issued == null
        ? ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE)
        : ExecutionOperations.success(json, ticketResult(issued));
  }

  private ExecutionExitFact registerOperation(
      UUID sourceExecutionId, UUID sourceEnvironment, UUID operationId, UUID targetEnvironment) {
    return store.transaction(
        tx -> {
          ExecutionExitFact sourceFact = tx.exits().find(sourceExecutionId).orElse(null);
          if (sourceFact == null
              || sourceFact.kind() != ExecutionExitKind.REMOTE
              || !sourceEnvironment.equals(value(sourceFact.environmentId()))) {
            return null;
          }
          var thread = tx.threads().lock(sourceFact.threadId()).orElse(null);
          if (thread == null || thread.executionControl().isStopped()) {
            return null;
          }
          var invocationSnapshot = tx.tools().find(sourceFact.invocationId()).orElse(null);
          if (invocationSnapshot == null) {
            return null;
          }
          var siblings = tx.tools().lockByAssistantEntry(invocationSnapshot.assistantEntryId());
          var invocation =
              siblings.stream()
                  .filter(candidate -> candidate.id().equals(sourceFact.invocationId()))
                  .findFirst()
                  .orElse(null);
          var work =
              tx.work()
                  .lock(new WorkTarget(WorkTargetType.TOOL, sourceFact.invocationId()))
                  .orElse(null);
          if (invocation == null
              || invocation.status() != ToolInvocationStatus.RUNNING
              || invocation.attempt() != sourceFact.attempt()
              || !invocation.threadId().equals(sourceFact.threadId())
              || !"shell".equals(invocation.call().toolName())
              || !sourceEnvironment.equals(value(invocation.requiredEnvironmentId()))
              || work == null
              || !work.isOwnedBy(sourceFact.ownerLeaseToken(), tx.now())) {
            return null;
          }
          EntryCurrentState current = tx.entries().loadCurrent(thread.headEntryId());
          if (current
              .openTurnStart()
              .filter(entry -> entry.id().equals(invocation.turnStartEntryId()))
              .isEmpty()) {
            return null;
          }
          ExecutionExitFact parent = tx.exits().find(sourceFact.parentExecutionId()).orElse(null);
          if (sourceFact.kind() != ExecutionExitKind.REMOTE
              || sourceFact.state() != ExecutionExitState.UNCONFIRMED
              || parent == null
              || parent.kind() != ExecutionExitKind.TOOL
              || parent.state() != ExecutionExitState.UNCONFIRMED) {
            return null;
          }
          try {
            sourceFact.requireRemoteParent(parent);
          } catch (IllegalArgumentException invalidParent) {
            return null;
          }
          if (targetEnvironment.equals(sourceEnvironment)) {
            return null;
          }
          if (tx.exits().find(operationId).isPresent()) {
            return null;
          }
          return ExecutionExitLedger.register(
              tx,
              operationId,
              sourceFact.threadId(),
              sourceFact.invocationId(),
              sourceFact.attempt(),
              sourceFact.ownerLeaseToken(),
              ExecutionExitKind.REMOTE,
              sourceFact.parentExecutionId(),
              EnvironmentId.of(targetEnvironment));
        });
  }

  private boolean confirmReceipt(
      EnvironmentId sourceEnvironment,
      UUID sourceExecutionId,
      UUID operationId,
      ExecutionExitState state) {
    UUID threadId =
        store.readSnapshot(
            tx -> {
              ExecutionExitFact source = tx.exits().find(sourceExecutionId).orElse(null);
              ExecutionExitFact operation = tx.exits().find(operationId).orElse(null);
              if (!validReceipt(tx, source, operation, sourceEnvironment.value())) {
                return null;
              }
              return source.threadId();
            });
    if (threadId == null) {
      return false;
    }
    return store.transaction(
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, threadId);
          ExecutionExitFact currentSource = tx.exits().find(sourceExecutionId).orElse(null);
          ExecutionExitFact currentOperation = tx.exits().find(operationId).orElse(null);
          if (!validReceipt(tx, currentSource, currentOperation, sourceEnvironment.value())) {
            return false;
          }
          var confirmation =
              ExecutionExitLedger.confirm(tx, currentOperation, state, tx.now()).orElse(null);
          if (confirmation == null) {
            return false;
          }
          ExecutionExitLedger.advanceAfterConfirmation(tx, threadId, confirmation);
          return true;
        });
  }

  private static boolean validSibling(
      HarnessStore.Transaction tx,
      ExecutionExitFact operation,
      UUID sourceExecutionId,
      UUID sourceEnvironment,
      UUID targetEnvironment) {
    ExecutionExitFact source = tx.exits().find(sourceExecutionId).orElse(null);
    return validReceipt(tx, source, operation, sourceEnvironment)
        && targetEnvironment.equals(value(operation.environmentId()));
  }

  private static boolean validReceipt(
      HarnessStore.Transaction tx,
      ExecutionExitFact source,
      ExecutionExitFact operation,
      UUID sourceEnvironment) {
    if (source == null
        || operation == null
        || source.kind() != ExecutionExitKind.REMOTE
        || operation.kind() != ExecutionExitKind.REMOTE
        || !sourceEnvironment.equals(value(source.environmentId()))
        || source.executionId().equals(operation.executionId())
        || !source.threadId().equals(operation.threadId())
        || !source.invocationId().equals(operation.invocationId())
        || source.attempt() != operation.attempt()
        || !source.ownerLeaseToken().equals(operation.ownerLeaseToken())
        || !source.parentExecutionId().equals(operation.parentExecutionId())
        || sourceEnvironment.equals(value(operation.environmentId()))) {
      return false;
    }
    ExecutionExitFact parent = tx.exits().find(source.parentExecutionId()).orElse(null);
    var invocation = tx.tools().find(source.invocationId()).orElse(null);
    if (parent == null
        || parent.kind() != ExecutionExitKind.TOOL
        || invocation == null
        || !"shell".equals(invocation.call().toolName())
        || !sourceEnvironment.equals(value(invocation.requiredEnvironmentId()))) {
      return false;
    }
    try {
      source.requireRemoteParent(parent);
      operation.requireRemoteParent(parent);
      return true;
    } catch (IllegalArgumentException invalidParent) {
      return false;
    }
  }

  private static Map<String, String> ticketResult(Issued issued) {
    return Map.of(
        "ticketRef", issued.ticketRef(),
        "ticket", issued.ticket(),
        "targetEnvironmentId", issued.target().environmentId().toString(),
        "targetInstanceId", issued.target().instanceId().toString(),
        "targetGeneration", issued.target().generation().toString(),
        "targetPublicKey", issued.target().publicKey());
  }

  private static boolean absoluteWorkdir(String workdir) {
    return workdir != null
        && workdir.length() <= DaemonWorkdirSyntax.MAX_LENGTH
        && (DaemonWorkdirSyntax.isAbsolutePath(workdir, DaemonOperatingSystem.LINUX)
            || DaemonWorkdirSyntax.isAbsolutePath(workdir, DaemonOperatingSystem.WINDOWS));
  }

  private static UUID parseId(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equals(text) ? id : null;
    } catch (IllegalArgumentException | NullPointerException invalid) {
      return null;
    }
  }

  private static UUID value(EnvironmentId id) {
    return id == null ? null : id.value();
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }
}
