package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.harness.builtin.BuiltinAgentExecutionMaterializer;

import java.util.Objects;
import java.util.UUID;

/** 按最新 Agent 配置为新建或恢复的 Agent branch 物化路由 settings。 */
@Component
public final class AgentBranchSettingsMaterializer {

  private final AgentRepository agentRepository;
  private final BuiltinAgentExecutionMaterializer builtinMaterializer;

  public AgentBranchSettingsMaterializer(
      AgentRepository agentRepository, BuiltinAgentExecutionMaterializer builtinMaterializer) {
    this.agentRepository = Objects.requireNonNull(agentRepository, "agentRepository");
    this.builtinMaterializer = Objects.requireNonNull(builtinMaterializer, "builtinMaterializer");
  }

  /** Resolve only inside the explicitly supplied owner's private Catalog. */
  public BranchSettings materialize(UUID ownerUserId, String agentName) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(agentName, "agentName");
    Agent agent = agentRepository.getByName(ownerUserId, agentName);
    if (agent == null || agent.archived()) {
      throw new IllegalArgumentException("subagent is unavailable: " + agentName);
    }
    return materialize(ownerUserId, agent);
  }

  /** Resolve a frozen Agent edge only inside the explicitly supplied owner's Catalog. */
  public BranchSettings materialize(UUID ownerUserId, UUID agentId, String expectedName) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(expectedName, "expectedName");
    Agent agent = agentRepository.getById(ownerUserId, agentId);
    if (agent == null || agent.archived() || !agent.name().equals(expectedName)) {
      throw new IllegalArgumentException("subagent is unavailable: " + expectedName);
    }
    return materialize(ownerUserId, agent);
  }

  private BranchSettings materialize(UUID ownerUserId, Agent agent) {
    String agentName = agent.name();
    ExecutionSelection execution = agent.execution();
    if (execution == null) {
      // 未配置的内置 Agent 不能被普通调用当作路由来源：明确拒绝，不猜测或回退。
      throw new IllegalArgumentException("agent execution is not configured: " + agentName);
    }
    if (BuiltinExecution.DRIVER.equals(execution.driver())) {
      execution =
          builtinMaterializer.materialize(
              ownerUserId, agent.defaultModelId(), agentName, execution);
    }
    return new BranchSettings(agent.name(), execution, null);
  }
}
