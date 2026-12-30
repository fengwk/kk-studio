package fun.fengwk.kkstudio.platform.harness.access;

/**
 * Business port for cross-transaction Thread operation occupancy owned by ChatSpace.
 *
 * <p>{@code ChatSpaceThreadOperations} satisfies this port directly ({@code implements
 * ThreadOperationGuard}) with its existing {@code public void requireFree(Long threadId)} method.
 */
public interface ThreadOperationGuard {

  /** Rejects with 409 when an operation currently occupies the Thread. */
  void requireFree(Long threadId);
}
