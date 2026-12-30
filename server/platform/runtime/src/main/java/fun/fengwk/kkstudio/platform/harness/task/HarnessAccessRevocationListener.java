package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery.Selection;

import java.util.Objects;

/**
 * Stops revoked Harness turns and remote executions after the primary mutation commits. Harness
 * owns the stop transactions.
 */
@Component
public class HarnessAccessRevocationListener {
  private final HarnessRuntime harness;
  private final HarnessRevocationQuery executions;
  private final HarnessExecutionEligibility eligibility;
  private final PostCommitDispatcher dispatcher;

  public HarnessAccessRevocationListener(
      HarnessRuntime harness,
      HarnessRevocationQuery executions,
      HarnessExecutionEligibility eligibility,
      PostCommitDispatcher dispatcher) {
    this.harness = Objects.requireNonNull(harness, "harness");
    this.executions = Objects.requireNonNull(executions, "executions");
    this.eligibility = Objects.requireNonNull(eligibility, "eligibility");
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
  }

  @Order(40)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onAccessRevoked(PlatformAccessRevokedEvent event) {
    dispatcher.submit(
        "Harness.onAccessRevoked", () -> stopRevoked(executions.dependenciesFor(event)));
  }

  @Order(40)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onShareRevoked(DirectShareRevoked event) {
    dispatcher.submit(
        "Harness.onShareRevoked", () -> stopRevoked(RevokedDependencies.share(event)));
  }

  private void stopRevoked(RevokedDependencies dependencies) {
    Selection selection = executions.select(dependencies);
    if (!selection.roots().isEmpty()) {
      harness.stopRevokedTurns(
          selection.roots(),
          identity -> dependencies.matches(identity) && eligibility.revoked(identity),
          (identity, fact) ->
              selection.remoteExecutions().contains(fact.executionId())
                  && eligibility.revoked(identity, fact));
    }
  }
}
