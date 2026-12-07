package fun.fengwk.kkstudio.platform.harness.task;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

/** Reads exactly one host context before admission. Only verified inputs are frozen. */
@Component
@Slf4j
public class BuiltinHostPreparation {
  private final EnvironmentHostQueries queries;

  public BuiltinHostPreparation(EnvironmentHostQueries queries) {
    this.queries = queries;
  }

  HostAgentContext read(
      HostStamp stamp,
      AgentSnapshot agent,
      String cwd,
      JsonNode skillNames,
      @Nullable String builtinAgentsMdPath) {
    var context =
        queries.agentContext(
            stamp,
            cwd,
            skillNames.valueStream().map(JsonNode::asString).toList(),
            builtinAgentsMdPath);
    if (!context.missingSkillNames().isEmpty()) {
      log.debug(
          "Agent {} version {}: {} selected skills were not found in Environment {}",
          agent.agentId(),
          agent.version(),
          context.missingSkillNames().size(),
          stamp.environmentId());
    }
    return context;
  }
}
