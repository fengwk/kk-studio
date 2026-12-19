package fun.fengwk.kkstudio.platform.harness.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.store.HarnessAccountEligibility;

import java.util.List;
import java.util.UUID;

/**
 * Used by one fixed-delay scheduler per node. The cursor wraps so newly active roots are revisited.
 */
public final class HarnessAccountEligibilitySweep {
  private static final Logger log = LoggerFactory.getLogger(HarnessAccountEligibilitySweep.class);
  private static final int PAGE_SIZE = 32;
  private static final UUID FIRST = new UUID(0, 0);

  private final HarnessRuntime harness;
  private final HarnessAccountEligibility accounts;
  private UUID after = FIRST;

  public HarnessAccountEligibilitySweep(
      HarnessRuntime harness, HarnessAccountEligibility accounts) {
    this.harness = harness;
    this.accounts = accounts;
  }

  public void sweep() {
    HarnessAccountEligibility.Page page;
    try {
      page = accounts.pageAfter(after, PAGE_SIZE);
    } catch (RuntimeException error) {
      log.warn("Failed to read the Harness account eligibility page", error);
      return;
    }
    for (UUID root : page.roots()) {
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
      after = root;
      if (!page.suspects().contains(root)) {
        continue;
      }
      try {
        // Rediscover the current identity under the tree lock. The page only identifies roots;
        // it never gives authority to stop a turn that replaced the one seen when paging.
        harness.stopRevokedTurns(List.of(root), accounts::revoked, accounts::revoked);
      } catch (RuntimeException error) {
        log.warn("Failed to recheck Harness account eligibility for root {}", root, error);
      }
    }
    if (page.roots().size() < PAGE_SIZE) {
      after = FIRST;
    }
  }
}
