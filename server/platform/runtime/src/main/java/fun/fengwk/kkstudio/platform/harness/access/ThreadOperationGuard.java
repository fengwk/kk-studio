package fun.fengwk.kkstudio.platform.harness.access;

import java.util.UUID;

/**
 * Business port for cross-transaction Thread operation occupancy owned by ChatSpace.
 *
 * <p>{@code ChatSpaceThreadOperations} satisfies this port directly ({@code implements
 * ThreadOperationGuard}) with its existing {@code public void requireFree(UUID threadId)} method.
 */
public interface ThreadOperationGuard {

  /** Rejects with 409 when an operation currently occupies the Thread. */
  void requireFree(UUID threadId);
}
