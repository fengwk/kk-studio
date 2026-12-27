package fun.fengwk.kkstudio.plugin.opencli;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubException.Kind;

/**
 * OpenCLI Hub 响应信封的字段读取与固定去敏协议错误。
 *
 * <p>所有字段读取都拒绝缺失、null 与类型不符；错误消息只描述协议事实，绝不回显远端原值。
 */
@Slf4j
final class OpenCliHubProtocol {

  private OpenCliHubProtocol() {}

  static OpenCliHubException malformed(String message) {
    return new OpenCliHubException(Kind.PROTOCOL, "Malformed OpenCLI Hub response: " + message);
  }

  static OpenCliHubException malformed(String message, Throwable cause) {
    log.warn(
        "Malformed OpenCLI Hub response: {} type={}", message, cause.getClass().getSimpleName());
    return new OpenCliHubException(Kind.PROTOCOL, "Malformed OpenCLI Hub response: " + message);
  }

  static JsonNode required(JsonNode node, String field) {
    if (node == null || !node.isObject()) {
      throw malformed("expected JSON object while reading " + field);
    }
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      throw malformed(field + " is required");
    }
    return value;
  }

  static boolean requiredBoolean(JsonNode node, String field) {
    JsonNode value = required(node, field);
    if (!value.isBoolean()) {
      throw malformed(field + " must be boolean");
    }
    return value.booleanValue();
  }
}
