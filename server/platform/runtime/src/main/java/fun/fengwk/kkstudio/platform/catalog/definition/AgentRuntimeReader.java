package fun.fengwk.kkstudio.platform.catalog.definition;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;

import java.util.Objects;
import java.util.UUID;

/** The single current-Agent reader used by admission, planning, limits and tasks. */
@Component
public class AgentRuntimeReader {

  private final AgentService agents;
  private final AgentRepository repository;
  private final AgentAccessQuery access;

  public AgentRuntimeReader(
      AgentService agents, AgentRepository repository, AgentAccessQuery access) {
    this.agents = Objects.requireNonNull(agents, "agents");
    this.repository = Objects.requireNonNull(repository, "repository");
    this.access = Objects.requireNonNull(access, "access");
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public AgentRuntime resolve(UUID agentId, @Nullable ExecutionSelection modelOverride) {
    var state = access.find(agentId).orElseThrow(() -> DomainException.notFound("agent"));
    Agent current = repository.getById(state.ownerUserId(), agentId);
    if (current == null || current.deleted()) {
      throw DomainException.notFound("agent");
    }
    return agents.resolveRuntime(agentId, state.ownerUserId(), current.version(), modelOverride);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public AgentRuntime resolve(
      UUID agentId,
      UUID expectedOwnerId,
      long expectedVersion,
      @Nullable ExecutionSelection modelOverride) {
    return agents.resolveRuntime(agentId, expectedOwnerId, expectedVersion, modelOverride);
  }

  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentRuntime readCurrent(
      UUID agentId, UUID authorizedOwnerId, @Nullable ExecutionSelection modelOverride) {
    return agents.resolveCurrentRuntime(agentId, authorizedOwnerId, modelOverride);
  }

  /** Reads current Agent tools and subagents without resolving its model. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public AgentRuntime readCurrentAgent(UUID agentId, UUID authorizedOwnerId) {
    return agents.resolveCurrentAgent(agentId, authorizedOwnerId);
  }
}
