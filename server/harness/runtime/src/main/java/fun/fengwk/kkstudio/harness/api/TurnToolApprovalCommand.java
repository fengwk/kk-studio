package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;

/**
 * A tool approval decision scoped to the single trusted actorId and turn that owns the invocation.
 */
public record TurnToolApprovalCommand(Long actorId, Long controlId, ToolApprovalCommand approval) {

  public TurnToolApprovalCommand {
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(approval, "approval");
  }
}
