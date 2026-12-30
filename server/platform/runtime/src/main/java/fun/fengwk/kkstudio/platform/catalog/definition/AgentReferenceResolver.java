package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;

/** Owner-scoped Agent reference lookup and deterministic active-reference locking. */
@AllArgsConstructor
@Component
public final class AgentReferenceResolver {
  private static final String RESOURCE = "agent";
  private final AgentRepository repository;

  Agent requireAgent(Long owner, Long id) {
    Agent agent = repository.getById(owner, id);
    if (agent == null || agent.deleted()) {
      throw DomainException.notFound(RESOURCE);
    }
    return agent;
  }

  boolean lockAndValidateReferences(Long owner, Long modelId, List<Long> subagentIds) {
    return repository.lockReferences(owner, modelId, subagentIds);
  }

  boolean lockMutationReferences(Long owner, Long id, Long modelId, List<Long> subagentIds) {
    return repository.lockMutationReferences(owner, id, modelId, subagentIds);
  }

  /** Callers lock Agent and Model rows first. */
  void lockSkills(Long owner, List<Long> skillIds) {
    if (!repository.lockSkills(owner, skillIds)) {
      throw DomainException.validation(RESOURCE, "skill reference is unavailable");
    }
  }

  void ensureNotReferencedAsSubagent(Long owner, Long id) {
    if (repository.existsReferencingSubagent(owner, id)) {
      throw DomainException.inUse("agent", "Agent is referenced by another Agent as a subagent");
    }
  }
}
