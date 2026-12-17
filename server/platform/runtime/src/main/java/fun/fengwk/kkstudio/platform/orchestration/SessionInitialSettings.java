package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;

import java.util.UUID;

/** Materializes the selected Agent under the platform's already acquired asset locks. */
@Service
public class SessionInitialSettings {
  private final AgentSnapshotResolver agents;

  public SessionInitialSettings(AgentSnapshotResolver agents) {
    this.agents = agents;
  }

  public TurnIdentity.AgentSnapshot resolve(
      UUID agentId, UUID authorizedOwnerId, @Nullable ExecutionSelection modelOverride) {
    var snapshot = agents.resolve(agentId, modelOverride);
    if (!snapshot.ownerId().equals(authorizedOwnerId)) {
      throw DomainException.conflict("ASSET_OWNER_CHANGED", "Agent authorization changed");
    }
    return snapshot;
  }
}
