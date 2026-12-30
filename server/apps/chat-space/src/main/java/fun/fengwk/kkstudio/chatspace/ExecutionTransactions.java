package fun.fengwk.kkstudio.chatspace;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Transaction boundaries for execution-scoped directory and schedule commands. */
final class ExecutionTransactions {
  private final TransactionTemplate reads;
  private final TransactionTemplate writes;

  ExecutionTransactions(PlatformTransactionManager manager) {
    reads = snapshot(manager);
    writes = new TransactionTemplate(manager);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  static TransactionTemplate snapshot(PlatformTransactionManager manager) {
    var snapshot = new TransactionTemplate(manager);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return snapshot;
  }

  ExecutionResult read(BooleanSupplier authorized, Supplier<ExecutionResult> command) {
    return reads.execute(
        status ->
            authorized.getAsBoolean()
                ? command.get()
                : ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
  }

  ExecutionResult write(BooleanSupplier authorized, Supplier<ExecutionResult> command) {
    if (!authorized.getAsBoolean()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    return writes.execute(
        status -> {
          ExecutionResult result = command.get();
          // Product locks can outlive the source execution. Check the latest committed state in
          // a fresh, consistent snapshot, not the READ COMMITTED product transaction.
          if (!Boolean.TRUE.equals(reads.execute(ignored -> authorized.getAsBoolean()))) {
            status.setRollbackOnly();
            return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
          }
          return result;
        });
  }
}
