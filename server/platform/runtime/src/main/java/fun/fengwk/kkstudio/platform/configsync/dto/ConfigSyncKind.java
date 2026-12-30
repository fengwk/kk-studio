package fun.fengwk.kkstudio.platform.configsync.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Arrays;

/**
 * Personal config-sync resource collections.
 *
 * <p>wire 值固定为小驼峰集合名；YAML 顶层键、inventory、导出选择与导入结果都用同一个值，前后端共享。
 */
public enum ConfigSyncKind {
  PROVIDERS("providers"),
  MODELS("models"),
  AGENTS("agents"),
  MCP_SERVERS("mcpServers"),
  SKILL_PACKAGES("skillPackages"),
  ENVIRONMENTS("environments"),
  PLUGINS("plugins");

  private final String wireValue;

  ConfigSyncKind(String wireValue) {
    this.wireValue = wireValue;
  }

  /** 固定 wire 值。 */
  @JsonValue
  public String wireValue() {
    return wireValue;
  }

  /** 按 wire 值解析；未知类别抛 {@link IllegalArgumentException}。 */
  @JsonCreator
  public static ConfigSyncKind fromWireValue(String value) {
    return Arrays.stream(values())
        .filter(kind -> kind.wireValue.equals(value))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("unknown config sync kind: " + value));
  }
}
