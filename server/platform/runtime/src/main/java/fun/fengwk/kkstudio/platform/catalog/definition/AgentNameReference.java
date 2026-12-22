package fun.fengwk.kkstudio.platform.catalog.definition;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.Map;

/** Portable names are resolved only at the import boundary; persisted references use UUIDs. */
public record AgentNameReference(String name, String environment) {
  public AgentNameReference {
    if (name == null
        || name.isBlank()
        || !name.equals(name.strip())
        || name.length() > 64
        || name.contains("/")) {
      throw new IllegalArgumentException("Agent reference name is invalid");
    }
    if (environment != null
        && (environment.isBlank()
            || !environment.equals(environment.strip())
            || environment.contains("/"))) {
      throw new IllegalArgumentException("Agent environment must be a non-blank environment name");
    }
  }

  public String key() {
    return environment == null ? name : environment + "/" + name;
  }

  public Object portableValue() {
    return environment == null ? name : Map.of("name", name, "environment", environment);
  }

  public JsonNode portable() {
    if (environment == null) {
      return HarnessJson.STRICT_DECIMAL.getNodeFactory().textNode(name);
    }
    return HarnessJson.STRICT_DECIMAL
        .createObjectNode()
        .put("name", name)
        .put("environment", environment);
  }

  public static AgentNameReference parse(JsonNode node) {
    if (node != null && node.isTextual()) {
      return new AgentNameReference(node.textValue(), null);
    }
    if (node != null
        && node.isObject()
        && node.size() == 2
        && node.path("name").isTextual()
        && node.path("environment").isTextual()) {
      return new AgentNameReference(
          node.path("name").textValue(), node.path("environment").textValue());
    }
    throw new IllegalArgumentException("Agent reference must be a name or {name, environment}");
  }

  public static AgentNameReference fromKey(String key) {
    int separator = key.indexOf('/');
    return separator < 0
        ? new AgentNameReference(key, null)
        : new AgentNameReference(key.substring(separator + 1), key.substring(0, separator));
  }
}
