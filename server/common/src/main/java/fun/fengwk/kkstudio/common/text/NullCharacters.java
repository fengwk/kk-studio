package fun.fengwk.kkstudio.common.text;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 外部只读文本与 JSON 树中 U+0000 的统一替换边界：U+0000 替换为 U+FFFD。
 *
 * <p>无 NUL 时文本与树都保持原实例，不重排字段也不重写 JSON 原文；有 NUL 时返回整棵重建后的新树。
 */
public final class NullCharacters {

  /** 装载或协议中无法承载的 NUL 统一替换为 Unicode 替换字符。 */
  private static final char REPLACEMENT = '\uFFFD';

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private NullCharacters() {}

  /** 把文本中的每个 U+0000 替换为 U+FFFD；无 NUL 时返回原字符串。 */
  public static String replace(String text) {
    Objects.requireNonNull(text, "text");
    if (text.indexOf('\0') < 0) {
      return text;
    }
    return text.replace('\0', REPLACEMENT);
  }

  /**
   * 把 JSON 树中所有字符串值与对象键里的 U+0000 替换为 U+FFFD。
   *
   * <p>无 NUL 时返回原节点实例；有 NUL 时保留原字段顺序重建整棵树。
   *
   * @throws IllegalArgumentException 替换后同一对象内出现重复键
   */
  public static JsonNode replace(JsonNode node) {
    Objects.requireNonNull(node, "node");
    return containsNull(node) ? rebuild(node) : node;
  }

  private static boolean containsNull(JsonNode node) {
    if (node.isString()) {
      return node.stringValue().indexOf('\0') >= 0;
    }
    if (node.isArray()) {
      for (JsonNode child : node) {
        if (containsNull(child)) {
          return true;
        }
      }
      return false;
    }
    if (node.isObject()) {
      for (Map.Entry<String, JsonNode> entry : node.properties()) {
        if (entry.getKey().indexOf('\0') >= 0 || containsNull(entry.getValue())) {
          return true;
        }
      }
    }
    return false;
  }

  private static JsonNode rebuild(JsonNode node) {
    if (node.isString()) {
      return NODES.textNode(replace(node.stringValue()));
    }
    if (node.isArray()) {
      ArrayNode copy = NODES.arrayNode();
      for (JsonNode child : node) {
        copy.add(rebuild(child));
      }
      return copy;
    }
    if (node.isObject()) {
      ObjectNode copy = NODES.objectNode();
      for (Map.Entry<String, JsonNode> entry : node.properties()) {
        String key = replace(entry.getKey());
        if (copy.has(key)) {
          throw new IllegalArgumentException("duplicate JSON field after NUL replacement");
        }
        copy.set(key, rebuild(entry.getValue()));
      }
      return copy;
    }
    return node;
  }

  /**
   * 返回 JSON 树中首个含 U+0000 的字符串值或对象键的路径；无 NUL 返回 empty。
   *
   * @param node 根节点
   * @return 与请求必填校验同风格的字段路径，例如 {@code answers[0][1]}；根字符串路径为空串
   */
  public static Optional<String> firstNullPath(JsonNode node) {
    Objects.requireNonNull(node, "node");
    return firstNullPath(node, "");
  }

  private static Optional<String> firstNullPath(JsonNode node, String path) {
    if (node.isString()) {
      return node.stringValue().indexOf('\0') >= 0 ? Optional.of(path) : Optional.empty();
    }
    if (node.isArray()) {
      for (int index = 0; index < node.size(); index++) {
        Optional<String> found = firstNullPath(node.get(index), path + "[" + index + "]");
        if (found.isPresent()) {
          return found;
        }
      }
      return Optional.empty();
    }
    if (node.isObject()) {
      for (Map.Entry<String, JsonNode> entry : node.properties()) {
        String key = entry.getKey();
        String child = path.isEmpty() ? key : path + "." + key;
        if (key.indexOf('\0') >= 0) {
          return Optional.of(child);
        }
        Optional<String> found = firstNullPath(entry.getValue(), child);
        if (found.isPresent()) {
          return found;
        }
      }
    }
    return Optional.empty();
  }
}
