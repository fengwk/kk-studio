package fun.fengwk.kkstudio.platform.harness.store;

import java.util.Objects;
import java.util.UUID;

/** Signals an uncommitted TURN_START blocked by an earlier pending workspace snapshot. */
public final class WorkspaceCheckpointPendingException extends RuntimeException {
  private final UUID threadId;
  private final UUID rootThreadId;

  public WorkspaceCheckpointPendingException(UUID threadId, UUID rootThreadId) {
    super("workspace checkpoint pending for root thread " + rootThreadId);
    this.threadId = Objects.requireNonNull(threadId, "threadId");
    this.rootThreadId = Objects.requireNonNull(rootThreadId, "rootThreadId");
  }

  public UUID threadId() {
    return threadId;
  }

  public UUID rootThreadId() {
    return rootThreadId;
  }
}
