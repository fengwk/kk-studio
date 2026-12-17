package fun.fengwk.kkstudio.platform.harness.tool.permission;

import fun.fengwk.kkstudio.platform.settings.permission.PermissionKeyValidator;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 以精确 {@code *} 或模型可见 tool name 为 key 的 ordered permission rules。 */
public record ToolSettings(Map<String, List<PermissionRule>> permission) {

  public ToolSettings {
    Objects.requireNonNull(permission, "permission");
    Map<String, List<PermissionRule>> copy = new LinkedHashMap<>();
    permission.forEach(
        (key, rules) -> {
          PermissionKeyValidator.requireValid(key, "permission key");
          copy.put(key, List.copyOf(Objects.requireNonNull(rules, "rules")));
        });
    permission = Collections.unmodifiableMap(copy);
  }

  public List<PermissionRule> globalRules() {
    return permission.getOrDefault(PermissionKeyValidator.GLOBAL_KEY, List.of());
  }

  public List<PermissionRule> rulesFor(String toolName) {
    return permission.getOrDefault(Objects.requireNonNull(toolName, "toolName"), List.of());
  }
}
