package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;
import java.util.UUID;

/** Non-secret Agent inspection for an Agent currently usable in the execution's space. */
@Component
class AgentInspectOperation implements ExecutionOperations.Operation {
  private final SpaceAccess access;
  private final ThreadWorkspaces workspaces;
  private final AgentAccessQuery agentAccess;
  private final AgentService agents;
  private final ObjectMapper json;

  AgentInspectOperation(
      SpaceAccess access,
      ThreadWorkspaces workspaces,
      AgentAccessQuery agentAccess,
      AgentService agents,
      ObjectMapper json) {
    this.access = access;
    this.workspaces = workspaces;
    this.agentAccess = agentAccess;
    this.agents = agents;
    this.json = json;
  }

  @Override
  public String name() {
    return "agent.inspect";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionResult execute(Execution execution, List<String> args) {
    if (args.size() != 1) {
      return AgentDiscoverySupport.invalid();
    }
    UUID agentId = Uuids.parseCanonicalOrNull(args.getFirst());
    if (agentId == null) {
      return AgentDiscoverySupport.invalid();
    }
    if (!authorized(execution, agentId)) {
      return AgentDiscoverySupport.forbidden();
    }
    UUID owner = agentAccess.activeOwners(List.of(agentId)).get(agentId);
    if (owner == null) {
      return AgentDiscoverySupport.forbidden();
    }
    var item =
        agents.sharedProjections(List.of(new AgentSharedProjection.Key(owner, agentId))).stream()
            .findFirst()
            .orElse(null);
    if (item == null) {
      return AgentDiscoverySupport.forbidden();
    }
    return ExecutionOperations.success(json, item);
  }

  private boolean authorized(Execution execution, UUID agentId) {
    return AgentDiscoverySupport.hasPlacement(execution, access, workspaces)
        && access.canUseAgent(execution.actor(), agentId, execution.space());
  }
}
