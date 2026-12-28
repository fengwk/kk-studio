package fun.fengwk.kkstudio.harness.api;

import java.util.Objects;
import java.util.UUID;

/**
 * A tool approval decision scoped to the single trusted actorId and turn that owns the invocation.
 */
public record TurnToolApprovalCommand(UUID actorId, UUID controlId, ToolApprovalCommand approval) {

  public TurnToolApprovalCommand {
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(approval, "approval");
  }
}
