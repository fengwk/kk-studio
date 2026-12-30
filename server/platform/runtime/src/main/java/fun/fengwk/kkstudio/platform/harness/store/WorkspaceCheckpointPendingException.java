package fun.fengwk.kkstudio.platform.harness.store;

import java.util.Objects;

/** Signals an uncommitted TURN_START blocked by an earlier pending workspace snapshot. */
public final class WorkspaceCheckpointPendingException extends RuntimeException {
  private final Long threadId;
  private final Long rootThreadId;

  public WorkspaceCheckpointPendingException(Long threadId, Long rootThreadId) {
    super("workspace checkpoint pending for root thread " + rootThreadId);
    this.threadId = Objects.requireNonNull(threadId, "threadId");
    this.rootThreadId = Objects.requireNonNull(rootThreadId, "rootThreadId");
  }

  public Long threadId() {
    return threadId;
  }

  public Long rootThreadId() {
    return rootThreadId;
  }
}
