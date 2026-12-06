package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.ActiveExecutionQuery;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.UUID;

/** Persists and validates remote Environment exec exit-ledger operations. */
@Component
public class PostgresqlEnvExecLedger {
  private final HarnessStore store;

  public PostgresqlEnvExecLedger(HarnessStore store) {
    this.store = store;
  }

  public boolean isRegistered(
      UUID operationId, UUID sourceExecutionId, UUID sourceEnvironment, UUID targetEnvironment) {
    return store.readSnapshot(
        tx ->
            tx.exits()
                .find(operationId)
                .filter(
                    fact ->
                        validSibling(
                                tx, fact, sourceExecutionId, sourceEnvironment, targetEnvironment)
                            && fact.accessRevokedAt() == null)
                .isPresent());
  }

  public boolean registerOperation(
      UUID sourceExecutionId, UUID sourceEnvironment, UUID operationId, UUID targetEnvironment) {
    return store.transaction(
        tx -> {
          ExecutionExitFact sourceFact = tx.exits().find(sourceExecutionId).orElse(null);
          if (sourceFact == null
              || targetEnvironment.equals(sourceEnvironment)
              || !sourceEnvironment.equals(value(sourceFact.environmentId()))) {
            return false;
          }
          ExecutionExitLedger.lockAncestorChain(tx, sourceFact.threadId());
          if (ActiveExecutionQuery.find(tx, sourceExecutionId).isEmpty()) {
            return false;
          }
          var parent = operationParent(tx, sourceFact);
          // LOCAL_TURN workers yield between polls; the managed execution, not that lease,
          // owns the command scope. Builtin shell still requires its running TOOL lease.
          if (parent == null
              || (sourceFact.kind() == ExecutionExitKind.REMOTE && !ownsToolLease(tx, sourceFact))
              || tx.exits().find(operationId).isPresent()) {
            return false;
          }
          ExecutionExitLedger.register(
              tx,
              operationId,
              sourceFact.threadId(),
              sourceFact.invocationId(),
              sourceFact.attempt(),
              sourceFact.ownerLeaseToken(),
              ExecutionExitKind.REMOTE,
              parent.executionId(),
              EnvironmentId.of(targetEnvironment));
          return true;
        });
  }

  private static boolean ownsToolLease(HarnessStore.Transaction tx, ExecutionExitFact source) {
    var invocation = tx.tools().find(source.invocationId()).orElse(null);
    return invocation != null
        && tx.tools().lockByAssistantEntry(invocation.assistantEntryId()).stream()
            .anyMatch(
                tool ->
                    tool.id().equals(source.invocationId())
                        && tool.status() == ToolInvocationStatus.RUNNING
                        && tool.attempt() == source.attempt())
        && tx.work()
            .lock(new WorkTarget(WorkTargetType.TOOL, source.invocationId()))
            .filter(work -> work.isOwnedBy(source.ownerLeaseToken(), tx.now()))
            .isPresent();
  }

  public boolean confirmExit(UUID sourceEnvironment, UUID sourceExecutionId, UUID operationId) {
    return confirmReceipt(
        sourceEnvironment, sourceExecutionId, operationId, ExecutionExitState.REMOTE_ACKNOWLEDGED);
  }

  public boolean confirmNotStarted(
      UUID sourceEnvironment, UUID sourceExecutionId, UUID operationId) {
    return confirmReceipt(
        sourceEnvironment, sourceExecutionId, operationId, ExecutionExitState.NOT_STARTED);
  }

  private boolean confirmReceipt(
      UUID sourceEnvironment, UUID sourceExecutionId, UUID operationId, ExecutionExitState state) {
    UUID threadId =
        store.readSnapshot(
            tx -> {
              ExecutionExitFact source = tx.exits().find(sourceExecutionId).orElse(null);
              ExecutionExitFact operation = tx.exits().find(operationId).orElse(null);
              if (!validReceipt(tx, source, operation, sourceEnvironment)) {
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
          if (!validReceipt(tx, currentSource, currentOperation, sourceEnvironment)) {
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
        || operation.kind() != ExecutionExitKind.REMOTE
        || !sourceEnvironment.equals(value(source.environmentId()))
        || source.executionId().equals(operation.executionId())
        || sourceEnvironment.equals(value(operation.environmentId()))) {
      return false;
    }
    var parent = operationParent(tx, source);
    if (parent == null) {
      return false;
    }
    try {
      operation.requireRemoteParent(parent);
      return true;
    } catch (IllegalArgumentException invalidParent) {
      return false;
    }
  }

  /** The receipt may arrive after the source stopped, was revoked, or exited. */
  private static ExecutionExitFact operationParent(
      HarnessStore.Transaction tx, ExecutionExitFact source) {
    if (source.kind() == ExecutionExitKind.LOCAL_TURN) {
      return source;
    }
    if (source.kind() != ExecutionExitKind.REMOTE) {
      return null;
    }
    ExecutionExitFact parent = tx.exits().find(source.parentExecutionId()).orElse(null);
    var invocation = tx.tools().find(source.invocationId()).orElse(null);
    if (parent == null
        || parent.kind() != ExecutionExitKind.TOOL
        || invocation == null
        || !"shell".equals(invocation.call().toolName())
        || !source.environmentId().equals(invocation.requiredEnvironmentId())) {
      return null;
    }
    try {
      source.requireRemoteParent(parent);
      return parent;
    } catch (IllegalArgumentException invalidParent) {
      return null;
    }
  }

  private static UUID value(EnvironmentId id) {
    return id == null ? null : id.value();
  }
}
