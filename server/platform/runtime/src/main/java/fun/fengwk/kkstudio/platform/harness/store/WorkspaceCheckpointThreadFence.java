package fun.fengwk.kkstudio.platform.harness.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;

/** Defers a THREAD claim until the workspace snapshot fence allows its next controlled turn. */
@Component
public class WorkspaceCheckpointThreadFence {
  private static final Logger log = LoggerFactory.getLogger(WorkspaceCheckpointThreadFence.class);

  /**
   * Crash-safety fallback only: the normal path clears the lease here and capture completion pulls
   * due time to now and notifies durable_work in the result transaction, waking THREAD immediately.
   */
  private static final Duration FALLBACK_DELAY = Duration.ofSeconds(5);

  private final ObjectProvider<HarnessStore> stores;

  public WorkspaceCheckpointThreadFence(ObjectProvider<HarnessStore> stores) {
    this.stores = Objects.requireNonNull(stores, "stores");
  }

  public Consumer<ClaimedWork> wrap(Consumer<ClaimedWork> delegate) {
    Objects.requireNonNull(delegate, "delegate");
    return claim -> {
      try {
        delegate.accept(claim);
      } catch (WorkspaceCheckpointPendingException pending) {
        reschedule(claim);
      }
    };
  }

  private void reschedule(ClaimedWork claim) {
    if (claim.target().type() != WorkTargetType.THREAD) {
      return;
    }
    try {
      stores
          .getObject()
          .transaction(
              tx -> {
                if (tx.work().lockClaimed(claim).isPresent()) {
                  tx.work().reschedule(claim, FALLBACK_DELAY);
                }
                return null;
              });
    } catch (RuntimeException failure) {
      log.warn("Failed to defer THREAD work {} behind workspace checkpoint", claim.target().id());
    }
  }
}
