package fun.fengwk.kkstudio.platform.harness.task;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.Objects;
import java.util.Optional;

/** Rechecks a tool call against the current Agent's allowed tools in the prepare transaction. */
@Component
public class CatalogToolExecutionAuthorization implements ToolExecutionAuthorization {

  private final AgentRuntimeReader agents;

  private final SpaceAccess spaceAccess;

  public CatalogToolExecutionAuthorization(SpaceAccess spaceAccess, AgentRuntimeReader agents) {
    this.spaceAccess = spaceAccess;
    this.agents = Objects.requireNonNull(agents, "agents");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public Optional<ToolInvocationError> check(TurnIdentity identity, ToolInvocationRequest request) {
    if (spaceAccess.revoked(identity)) {
      return Optional.of(denied(request));
    }
    AgentRuntime agent;
    try {
      agent = agents.readCurrentAgent(identity.agent().agentId(), identity.agent().ownerId());
    } catch (DomainException unavailable) {
      if (unavailable.code() == DomainErrorCode.NOT_FOUND
          && "agent".equals(unavailable.resource())) {
        return Optional.of(denied(request));
      }
      throw unavailable;
    }
    boolean hasSubagents =
        agent.subagents().stream()
            .anyMatch(subagent -> AgentTools.eligibleSubagent(subagent, identity.placement()));
    if (!(agent.agent().config() instanceof AgentConfig.Builtin builtin)) {
      return Optional.of(denied(request));
    }
    return AgentTools.withDerived(builtin.tools(), hasSubagents).contains(request.call().toolName())
        ? Optional.empty()
        : Optional.of(denied(request));
  }

  private static ToolInvocationError denied(ToolInvocationRequest request) {
    return new ToolInvocationError(
        "TOOL_NOT_ALLOWED",
        "Tool \"" + request.call().toolName() + "\" is no longer allowed for this Agent");
  }
}
