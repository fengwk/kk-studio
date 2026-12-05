package fun.fengwk.kkstudio.harness.spi;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.util.UUID;

/**
 * Platform read ports; callers resolve them under their authorization locks before entering
 * Harness.
 */
public interface TurnInputs {

  /** Resolves the selected Agent and optional already authorized override without secret values. */
  TurnIdentity.AgentSnapshot agent(UUID agentId, ExecutionSelection modelOverride);

  /** Resolves authoritative session placement. Null is reserved for work with no environment. */
  TurnIdentity.Placement placement(UUID sessionId);
}
