package fun.fengwk.kkstudio.harness.codec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code harness.codec} 内多个 codec 共用的严格 JSON 字段读写原语。
 *
 * <p>每个方法对应一种确定的缺失、类型与空白约束；同名但约束不同的方法不在此合并，避免改变错误消息或拒绝语义。
 */
final class CodecFieldSupport {

  private CodecFieldSupport() {}

  /** 读取必填文本字段；缺失或非文本按字段名拒绝，不检查空白。 */
  static String text(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (!value.isString()) {
      throw new IllegalArgumentException(field + " must be text");
    }
    return value.stringValue();
  }

  /** 读取必填文本字段；缺失、null 或非文本按上下文档拒绝，不检查空白。 */
  static String text(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be text");
    }
    return value.stringValue();
  }

  /** 读取必填非空白文本字段；缺失、非文本或空白按上下文档拒绝。 */
  static String requiredText(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    return requiredText(value, field, context);
  }

  /** 校验并读取必填非空白文本节点；缺失、非文本或空白按上下文档拒绝。 */
  static String requiredText(JsonNode value, String field, String context) {
    if (!value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be text");
    }
    String text = value.stringValue();
    if (text.isBlank()) {
      throw new IllegalArgumentException(context + "." + field + " must not be blank");
    }
    return text;
  }

  /** 读取必填布尔字段；缺失或非布尔按上下文档拒绝。 */
  static boolean requiredBoolean(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!value.isBoolean()) {
      throw new IllegalArgumentException(context + "." + field + " must be boolean");
    }
    return value.booleanValue();
  }

  /** 读取必填非负整数字段；缺失、非整数或负值按上下文档拒绝。 */
  static int requiredNonNegativeInt(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
      throw new IllegalArgumentException(context + "." + field + " must be a non-negative integer");
    }
    return value.intValue();
  }

  /** 写入可空 long 字段：null 输出显式 null。 */
  static void putNullableLong(ObjectNode node, String field, Long value) {
    if (value == null) {
      node.putNull(field);
    } else {
      node.put(field, value);
    }
  }
}
