package fun.fengwk.kkstudio.platform.harness.task;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Frozen facts used to compose one BuiltinAgent system prompt. */
public record AgentPromptInput(
    String agentInstructions,
    CurrentEnvironmentContext currentEnvironment,
    List<String> toolNames,
    List<SubagentBinding> subagents,
    UUID chatSpaceId,
    UUID sessionId,
    UUID threadId,
    String cwd,
    String architecture,
    List<String> pluginNames,
    HostAgentContext hostContext) {

  public AgentPromptInput {
    currentEnvironment = Objects.requireNonNull(currentEnvironment, "currentEnvironment");
    toolNames = List.copyOf(Objects.requireNonNull(toolNames, "toolNames"));
    subagents = List.copyOf(Objects.requireNonNull(subagents, "subagents"));
    pluginNames = List.copyOf(Objects.requireNonNull(pluginNames, "pluginNames"));
    hostContext = Objects.requireNonNull(hostContext, "hostContext");
  }
}
