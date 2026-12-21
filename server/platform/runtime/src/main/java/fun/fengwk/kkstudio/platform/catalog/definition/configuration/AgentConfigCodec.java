package fun.fengwk.kkstudio.platform.catalog.definition.configuration;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSkillNames;
import fun.fengwk.kkstudio.platform.catalog.definition.SubagentNames;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Agent 类型化配置校验与 JSON 编码。 */
@Component
public class AgentConfigCodec {

  private final ObjectMapper objectMapper;

  public AgentConfigCodec(ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
  }

  public String encode(AgentConfigDTO config) {
    validate(config);
    try {
      return objectMapper.writeValueAsString(config);
    } catch (JacksonException error) {
      throw new IllegalArgumentException("agent config cannot be serialized", error);
    }
  }

  private static void validate(AgentConfigDTO config) {
    if (config == null) {
      throw new IllegalArgumentException("agent config is required");
    }
    validateToolNames(config.getTools());
    validateSkills(config.getSkills());
    validateSubagents(config.getSubagents());
  }

  /** Skill names are shape-checked but resolved only by the host runtime. */
  private static void validateSkills(List<String> skills) {
    AgentSkillNames.validateAll(skills);
  }

  private static void validateToolNames(List<String> values) {
    if (values == null) {
      throw new IllegalArgumentException("agent config tools is required");
    }
    Set<String> seen = new HashSet<>();
    for (String value : values) {
      if (!ToolDescriptor.isValidName(value)) {
        throw new IllegalArgumentException(
            "agent config tools must contain valid model-visible tool names: " + value);
      }
      if (!seen.add(value)) {
        throw new IllegalArgumentException(
            "agent config tools must not contain duplicates: " + value);
      }
    }
  }

  private static void validateSubagents(List<String> values) {
    if (values == null) {
      throw new IllegalArgumentException("agent config subagents is required");
    }
    Set<String> seen = new HashSet<>();
    for (String value : values) {
      SubagentNames.require(value);
      if (!seen.add(value)) {
        throw new IllegalArgumentException(
            "agent config subagents must not contain duplicates: " + value);
      }
    }
  }
}
