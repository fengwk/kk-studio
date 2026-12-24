package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;

import java.util.Objects;
import java.util.UUID;

/** Materializes branch settings for an Agent without copying mutable defaults. */
@Component
public final class AgentBranchSettingsMaterializer {

  private final AgentRepository agentRepository;

  public AgentBranchSettingsMaterializer(AgentRepository agentRepository) {
    this.agentRepository = Objects.requireNonNull(agentRepository, "agentRepository");
  }

  /** Resolve a current Agent edge only inside the explicitly supplied owner's Catalog. */
  public BranchSettings materialize(UUID ownerUserId, UUID agentId, String expectedName) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(expectedName, "expectedName");
    Agent agent = agentRepository.getById(ownerUserId, agentId);
    if (agent == null || agent.deleted() || !agent.name().equals(expectedName)) {
      throw new IllegalArgumentException("subagent is unavailable: " + expectedName);
    }
    return new BranchSettings(agentId, null);
  }
}
