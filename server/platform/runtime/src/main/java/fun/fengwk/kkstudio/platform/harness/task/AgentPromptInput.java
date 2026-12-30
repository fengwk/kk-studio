package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.List;
import java.util.Objects;

/**
 * Frozen facts used to compose one BuiltinAgent system prompt.
 *
 * @param delegated whether another agent delegated this turn and receives its final message
 */
public record AgentPromptInput(
    String agentInstructions,
    boolean delegated,
    List<String> toolNames,
    List<String> cliPermissions,
    List<SubagentBinding> subagents,
    CollaborationContext collaboration,
    HostAgentContext hostContext) {

  public AgentPromptInput {
    collaboration = Objects.requireNonNull(collaboration, "collaboration");
    toolNames = List.copyOf(Objects.requireNonNull(toolNames, "toolNames"));
    cliPermissions = List.copyOf(cliPermissions);
    subagents = List.copyOf(Objects.requireNonNull(subagents, "subagents"));
    hostContext = Objects.requireNonNull(hostContext, "hostContext");
  }
}
