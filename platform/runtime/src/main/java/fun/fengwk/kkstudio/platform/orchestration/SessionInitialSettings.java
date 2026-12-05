package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;

import java.util.UUID;

/** Materializes the selected Agent under the platform's already acquired asset locks. */
@Service
public class SessionInitialSettings {
  private final HarnessTurnInputs.AgentSnapshotResolver agents;

  public SessionInitialSettings(HarnessTurnInputs.AgentSnapshotResolver agents) {
    this.agents = agents;
  }

  public TurnIdentity.AgentSnapshot resolveBuiltin(
      UUID agentId, UUID authorizedOwnerId, @Nullable ModelSelection modelOverride) {
    return resolve(
        agentId,
        authorizedOwnerId,
        modelOverride == null ? null : BuiltinExecution.of(modelOverride));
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
