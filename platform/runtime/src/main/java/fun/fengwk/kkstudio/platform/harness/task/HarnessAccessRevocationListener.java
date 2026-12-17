package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery.Selection;
import fun.fengwk.kkstudio.platform.orchestration.RevokedDependencies;

import java.util.Objects;

/**
 * Stops revoked Harness turns and remote executions in an independent short transaction after the
 * primary account, asset, delegation, or scope mutation commits.
 */
@Component
public class HarnessAccessRevocationListener {
  private final HarnessRuntime harness;
  private final HarnessRevocationQuery executions;

  public HarnessAccessRevocationListener(
      HarnessRuntime harness, HarnessRevocationQuery executions) {
    this.harness = Objects.requireNonNull(harness, "harness");
    this.executions = Objects.requireNonNull(executions, "executions");
  }

  @Order(40)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void onAccessRevoked(PlatformAccessRevokedEvent event) {
    RevokedDependencies dependencies = executions.dependenciesFor(event);
    Selection selection = executions.select(dependencies);
    if (!selection.roots().isEmpty()) {
      harness.stopRevokedTurns(
          selection.roots(),
          dependencies::matches,
          (identity, fact) -> selection.remoteExecutions().contains(fact.executionId()));
    }
  }
}
