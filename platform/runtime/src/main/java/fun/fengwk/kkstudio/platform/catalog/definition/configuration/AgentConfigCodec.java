package fun.fengwk.kkstudio.platform.catalog.definition.configuration;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSkillNames;
import fun.fengwk.kkstudio.platform.catalog.definition.SubagentNames;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Agent 结构化配置的唯一持久化 JSON 边界。 */
@Component
public class AgentConfigCodec {

  private final ObjectMapper objectMapper;
  private final ObjectReader configReader;

  public AgentConfigCodec(ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    ObjectMapper strictMapper =
        objectMapper
            .rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfig(
                LogicalType.Integer,
                config ->
                    config
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            .withCoercionConfig(
                LogicalType.Boolean,
                config ->
                    config
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            .withCoercionConfig(
                LogicalType.Textual,
                config ->
                    config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();
    this.configReader = strictMapper.readerFor(AgentConfigDTO.class);
  }

  public AgentConfigDTO decode(String configJson) {
    if (configJson == null || configJson.isBlank()) {
      throw new IllegalStateException("stored agent config is blank");
    }
    try {
      AgentConfigDTO config = configReader.readValue(configJson);
      try {
        validate(config);
      } catch (IllegalArgumentException error) {
        throw new IllegalStateException("stored agent config is incomplete", error);
      }
      return config;
    } catch (JacksonException error) {
      throw new IllegalStateException("stored agent config is invalid", error);
    }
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
    if (skills == null) {
      throw new IllegalArgumentException("agent config skills is required");
    }
    Set<String> seen = new HashSet<>();
    for (String skill : skills) {
      try {
        AgentSkillNames.require(skill);
      } catch (IllegalArgumentException error) {
        throw new IllegalArgumentException(
            "agent config skills must contain canonical names: " + skill, error);
      }
      if (!seen.add(skill)) {
        throw new IllegalArgumentException(
            "agent config skills must not contain duplicates: " + skill);
      }
    }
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
