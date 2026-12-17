package fun.fengwk.kkstudio.platform.harness.store;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.execution.RemoteExitReconciler.EnvironmentOperations;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/** Queries receipts directly from the locally owned target, irrespective of source authority. */
@Slf4j
public final class EnvOperationExitQueries implements EnvironmentOperations {
  private final UUID node;
  private final PostgresqlEnvOperationLedger ledger;
  private final EnvironmentDaemonServer daemons;
  private final Executor executor;
  private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

  public EnvOperationExitQueries(
      UUID node,
      PostgresqlEnvOperationLedger ledger,
      EnvironmentDaemonServer daemons,
      Executor executor) {
    this.node = node;
    this.ledger = ledger;
    this.daemons = daemons;
    this.executor = executor;
  }

  @Override
  public boolean includes(UUID operationId) {
    return ledger.find(operationId).isPresent();
  }

  @Override
  public void reconcile(EnvironmentId readyTarget) {
    for (var route : ledger.dueRoutes(node, readyTarget)) {
      if (!inFlight.add(route.environment())) {
        continue;
      }
      boolean pending = false;
      try {
        var keys = ledger.dueOperations(route, readyTarget != null);
        if (keys.isEmpty()) {
          continue;
        }
        var query =
            EnvOperationReceiptQuery.newBuilder()
                .setRequestId(UUID.randomUUID().toString())
                .addAllOperations(keys)
                .build();
        var response =
            daemons.queryEnvOperationReceipts(
                EnvironmentId.of(route.environment()), route.instance(), route.generation(), query);
        if (response.isEmpty()) {
          keys.forEach(key -> ledger.defer(route, key));
          continue;
        }
        response
            .orElseThrow()
            .whenCompleteAsync(
                (result, error) -> {
                  try {
                    if (error == null) {
                      result.getReceiptsList().forEach(receipt -> ledger.accept(route, receipt));
                    } else {
                      keys.forEach(key -> ledger.defer(route, key));
                    }
                  } catch (RuntimeException failure) {
                    log.warn(
                        "env operation receipt processing failed: {}",
                        failure.getClass().getSimpleName());
                  } finally {
                    inFlight.remove(route.environment());
                  }
                },
                executor);
        pending = true;
      } finally {
        if (!pending) {
          inFlight.remove(route.environment());
        }
      }
    }
  }
}
