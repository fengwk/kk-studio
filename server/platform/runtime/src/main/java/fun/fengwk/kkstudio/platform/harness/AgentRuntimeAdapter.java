package fun.fengwk.kkstudio.platform.harness;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;

/** Adapts current Catalog facts to Harness history identities at the platform boundary. */
public final class AgentRuntimeAdapter {
  private AgentRuntimeAdapter() {}

  public static TurnIdentity.AgentRef ref(AgentRuntime agent) {
    return new TurnIdentity.AgentRef(agent.agentId(), agent.ownerId(), agent.driverId());
  }
}
