package fun.fengwk.kkstudio.harness.api.entry;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * branch 冻结的不可变执行选择：Driver 标识符 + 规范化的 Driver settings JSON object。
 *
 * <p>{@code driver} 必须符合 {@code ^[a-z][a-z0-9-]{0,31}$}。{@code settingsJson} 在构造时被规范化为
 * 键按字典序递归排序、无空白的 JSON object 文本，因此本对象的 {@code equals} 与 {@code hashCode} 直接等价于语义比较。
 */
public record ExecutionSelection(String driver, String settingsJson) {

  private static final Pattern DRIVER_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");
  private static final ObjectMapper MAPPER = HarnessJson.STRICT_DECIMAL;

  public ExecutionSelection {
    driver = requireCanonicalDriver(driver, "driver");
    settingsJson = normalizeSettingsJson(settingsJson, "settingsJson");
  }

  private static String requireCanonicalDriver(String value, String field) {
    Objects.requireNonNull(value, field);
    if (!DRIVER_PATTERN.matcher(value).matches()) {
      throw new IllegalArgumentException(field + " must match ^[a-z][a-z0-9-]{0,31}$: " + value);
    }
    return value;
  }

  private static String normalizeSettingsJson(String raw, String field) {
    Objects.requireNonNull(raw, field);
    JsonNode node;
    try {
      node = JsonCodecSupport.readTree(MAPPER, raw);
    } catch (JacksonException error) {
      throw new IllegalArgumentException(field + " must be valid JSON", error);
    }
    if (node == null || !node.isObject()) {
      throw new IllegalArgumentException(field + " must be a JSON object");
    }
    JsonNode normalized = HarnessJson.canonicalTree(node);
    try {
      return MAPPER.writeValueAsString(normalized);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot normalize " + field, error);
    }
  }
}
