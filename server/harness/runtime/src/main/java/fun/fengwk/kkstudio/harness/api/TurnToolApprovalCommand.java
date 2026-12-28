package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/**
 * A tool approval decision scoped to the single trusted actorId and turn that owns the invocation.
 */
public record TurnToolApprovalCommand(UUID actorId, UUID turnId, ToolApprovalCommand approval) {

  public TurnToolApprovalCommand {
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(approval, "approval");
  }
}
