package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.TreeSet;

/** Resolves Agent and subagent references. */
@AllArgsConstructor
@Component
public final class AgentReferenceResolver {

  private static final String AGENT_RESOURCE = "agent";

  private final AgentRepository agentRepository;

  Agent requireAgent(String name) {
    Agent definition = agentRepository.getByName(name);
    if (definition == null) {
      throw DomainException.notFound(AGENT_RESOURCE);
    }
    return definition;
  }

  Agent requireAgentForUpdate(String name) {
    Agent definition = agentRepository.getByNameForUpdate(name);
    if (definition == null) {
      throw DomainException.notFound(AGENT_RESOURCE);
    }
    return definition;
  }

  /**
   * 创建 Agent 时锁定并校验 subagents allowlist 中的既有 Agent。
   *
   * <p>自身引用无需预先存在：目标行将在同一事务中插入；其它名称仍必须存在并加锁。
   */
  void requireSubagentsForCreate(String agentName, List<String> names) {
    for (String name : names.stream().sorted().toList()) {
      if (!name.equals(agentName)) {
        requireAgentForUpdate(name);
      }
    }
  }

  /**
   * 以统一名称顺序锁定待更新 Agent 与其新 allowlist，避免交叉引用更新形成反向行锁顺序。
   *
   * @return 已锁定的待更新 Agent
   */
  Agent requireAgentAndSubagentsForUpdate(String agentName, List<String> subagentNames) {
    TreeSet<String> names = new TreeSet<>(subagentNames);
    names.add(agentName);
    Agent target = null;
    for (String name : names) {
      Agent definition = requireAgentForUpdate(name);
      if (name.equals(agentName)) {
        target = definition;
      }
    }
    return target;
  }

  void ensureNotReferencedAsSubagent(String name) {
    if (agentRepository.existsReferencingSubagent(name)) {
      throw DomainException.inUse(
          AGENT_RESOURCE,
          AGENT_RESOURCE + " is referenced by another agent subagents allowlist: " + name);
    }
  }
}
