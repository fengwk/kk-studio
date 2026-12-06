package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.stereotype.Component;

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
              || sourceFact.kind() != ExecutionExitKind.REMOTE
              || !sourceEnvironment.equals(value(sourceFact.environmentId()))) {
            return false;
          }
          var thread = tx.threads().lock(sourceFact.threadId()).orElse(null);
          if (thread == null
              || thread.executionControl().isStopped()
              || tx.exits()
                  .find(sourceExecutionId)
                  .filter(
                      fact ->
                          fact.state() == ExecutionExitState.UNCONFIRMED
                              && fact.accessRevokedAt() == null)
                  .isEmpty()) {
            return false;
          }
          var invocationSnapshot = tx.tools().find(sourceFact.invocationId()).orElse(null);
          if (invocationSnapshot == null) {
            return false;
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
            return false;
          }
          EntryCurrentState current = tx.entries().loadCurrent(thread.headEntryId());
          if (current
              .openTurnStart()
              .filter(entry -> entry.id().equals(invocation.turnStartEntryId()))
              .isEmpty()) {
            return false;
          }
          ExecutionExitFact parent = tx.exits().find(sourceFact.parentExecutionId()).orElse(null);
          if (parent == null
              || parent.kind() != ExecutionExitKind.TOOL
              || parent.state() != ExecutionExitState.UNCONFIRMED
              || parent.accessRevokedAt() != null) {
            return false;
          }
          try {
            sourceFact.requireRemoteParent(parent);
          } catch (IllegalArgumentException invalidParent) {
            return false;
          }
          if (targetEnvironment.equals(sourceEnvironment)) {
            return false;
          }
          if (tx.exits().find(operationId).isPresent()) {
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
              sourceFact.parentExecutionId(),
              EnvironmentId.of(targetEnvironment));
          return true;
        });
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

  private static UUID value(EnvironmentId id) {
    return id == null ? null : id.value();
  }
}
