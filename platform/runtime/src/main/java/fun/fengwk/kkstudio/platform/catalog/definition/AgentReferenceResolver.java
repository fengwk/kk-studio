package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;

/** Owner-scoped Agent reference lookup and deterministic active-reference locking. */
@AllArgsConstructor
@Component
public final class AgentReferenceResolver {
  private static final String RESOURCE = "agent";
  private final AgentRepository repository;

  Agent requireAgent(UUID owner, String name) {
    Agent agent = repository.getByName(owner, name);
    if (agent == null || agent.archived()) {
      throw DomainException.notFound(RESOURCE);
    }
    return agent;
  }

  Agent requireAgentForUpdate(UUID owner, UUID id) {
    Agent agent = repository.getByIdForUpdate(owner, id);
    if (agent == null || agent.archived()) {
      throw DomainException.notFound(RESOURCE);
    }
    return agent;
  }

  boolean lockAndValidateReferences(UUID owner, UUID modelId, List<UUID> subagentIds) {
    return repository.lockReferences(owner, modelId, subagentIds);
  }

  boolean lockMutationReferences(UUID owner, UUID id, UUID modelId, List<UUID> subagentIds) {
    return repository.lockMutationReferences(owner, id, modelId, subagentIds);
  }

  void ensureNotReferencedAsSubagent(UUID owner, UUID id) {
    if (repository.existsReferencingSubagent(owner, id)) {
      throw DomainException.conflict(
          "RESOURCE_IN_USE", "Agent is referenced by another Agent as a subagent");
    }
  }
}
