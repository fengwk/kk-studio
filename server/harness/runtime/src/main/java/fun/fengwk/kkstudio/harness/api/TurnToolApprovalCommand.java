package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;

/**
 * A tool approval decision scoped to the single trusted actorId and turn that owns the invocation.
 */
public record TurnToolApprovalCommand(Long actorId, Long controlId, ToolApprovalCommand approval) {

  public TurnToolApprovalCommand {
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(approval, "approval");
  }
}
