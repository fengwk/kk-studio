package fun.fengwk.kkstudio.harness.environment.capability;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.schema.InputValidator;

import java.util.Objects;

/**
 * 结构化的 Environment Capability 调用请求。
 *
 * <p>调用 ID 拥有非空/非空白要求；入参 JSON 在构造期校验为合法 JSON 对象。
 */
public record EnvironmentCapabilityCall(String id, String argumentsJson) {

  public EnvironmentCapabilityCall {
    id = requireNonBlank(id, "id");
    argumentsJson = JsonValues.requireJsonObject(argumentsJson, "argumentsJson");
  }

  /**
   * 严格校验已由工具入口归一化的参数，不重复执行参数容错。
   *
   * @return 校验通过的当前调用。
   */
  public EnvironmentCapabilityCall validateFor(EnvironmentCapabilityDescriptor descriptor) {
    Objects.requireNonNull(descriptor, "descriptor");
    InputValidator.validate(argumentsJson, descriptor.inputSchema());
    if (EnvironmentCapabilityIds.AGENT_CONTEXT.equals(descriptor.id())) {
      for (JsonNode skillId : JsonValues.readTree(argumentsJson).path("skillIds")) {
        DecimalLongs.parsePositive(skillId.stringValue(), "skillIds");
      }
    } else if (EnvironmentCapabilityIds.HOST_WORKSPACE.equals(descriptor.id())) {
      JsonNode arguments = JsonValues.readTree(argumentsJson);
      validateIdIfPresent(arguments, "sessionId");
      validateIdIfPresent(arguments, "threadId");
    }
    return this;
  }

  private static void validateIdIfPresent(JsonNode arguments, String field) {
    if (arguments.has(field)) {
      DecimalLongs.parsePositive(arguments.get(field).stringValue(), field);
    }
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value.strip();
  }
}
