package fun.fengwk.kkstudio.common.json;

import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 严格 JSON codec 共用的节点读取、字段集合校验与写出原语。
 *
 * <p>本类是“节点必须是 object/array”、“字段集合精确/必填加可选”与字段类型/数值范围约束的唯一实现，harness、platform、web 与产品的 codec
 * 都调用这里；各 codec 只决定字段集合、上下文名称与业务语义（如 canonical UUID、枚举），不复制校验逻辑。带 {@code context} 的字段读取方法以 {@code
 * <context>.<field> must be …} 报告错误；不带 context 的原语保留给只依赖字段名的调用方。
 *
 * <p>{@link #requireFields} 的错误消息回显实际与期望字段名，因此只用于本系统定义的结构，不用于上游 opaque payload。
 */
public final class JsonCodecSupport {

  private JsonCodecSupport() {}

  /** 要求节点是非 null 的 object；null 与非 object 统一按“必须是 JSON object”拒绝。 */
  public static ObjectNode object(JsonNode value, String name) {
    if (!(value instanceof ObjectNode object)) {
      throw new IllegalArgumentException(name + " must be a JSON object");
    }
    return object;
  }

  public static ArrayNode array(JsonNode value, String name) {
    if (!(value instanceof ArrayNode array)) {
      throw new IllegalArgumentException(name + " must be an array");
    }
    return array;
  }

  public static String text(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString()) {
      throw new IllegalArgumentException(field + " must be text");
    }
    return value.stringValue();
  }

  /** 读取必填文本字段，允许空串；缺失、null 或非文本按上下文拒绝。 */
  public static String requiredText(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be text");
    }
    return value.stringValue();
  }

  /** 读取必填非空白文本字段；缺失、null、非文本或空白按上下文拒绝。 */
  public static String requiredNonBlankText(ObjectNode node, String field, String context) {
    String text = requiredText(node, field, context);
    if (text.isBlank()) {
      throw new IllegalArgumentException(context + "." + field + " must not be blank");
    }
    return text;
  }

  /** 读取可空文本字段：缺失或 JSON null 返回 null；其他非文本按上下文拒绝。 */
  public static String nullableText(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException(context + "." + field + " must be text or null");
    }
    return value.stringValue();
  }

  public static String decodeNullableText(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isString()) {
      throw new IllegalArgumentException(field + " must be text or null");
    }
    return value.stringValue();
  }

  public static boolean bool(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isBoolean()) {
      throw new IllegalArgumentException(field + " must be boolean");
    }
    return value.booleanValue();
  }

  /** 读取必填布尔字段；缺失、null 或非布尔按上下文拒绝。 */
  public static boolean requiredBoolean(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || !value.isBoolean()) {
      throw new IllegalArgumentException(context + "." + field + " must be boolean");
    }
    return value.booleanValue();
  }

  /** 读取可空布尔字段：缺失或 JSON null 返回 null；其他非布尔按上下文拒绝。 */
  public static Boolean nullableBoolean(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isBoolean()) {
      throw new IllegalArgumentException(context + "." + field + " must be boolean or null");
    }
    return value.booleanValue();
  }

  public static long nonNegativeLong(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException(field + " must be a non-negative integer");
    }
    long parsed = value.longValue();
    if (parsed < 0) {
      throw new IllegalArgumentException(field + " must be a non-negative integer");
    }
    return parsed;
  }

  /** 读取必填非负 int 字段；缺失、null、非整数、越界或负值按上下文拒绝。 */
  public static int requiredNonNegativeInt(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!isInt(value) || value.intValue() < 0) {
      throw new IllegalArgumentException(context + "." + field + " must be a non-negative integer");
    }
    return value.intValue();
  }

  /** 读取必填正 int 字段；缺失、null、非整数、越界或非正值按上下文拒绝。 */
  public static int requiredPositiveInt(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!isInt(value) || value.intValue() <= 0) {
      throw new IllegalArgumentException(context + "." + field + " must be a positive integer");
    }
    return value.intValue();
  }

  /** 读取必填非负 long 字段；缺失、null、非整数、越界或负值按上下文拒绝。 */
  public static long requiredNonNegativeLong(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!isLong(value) || value.longValue() < 0) {
      throw new IllegalArgumentException(context + "." + field + " must be a non-negative integer");
    }
    return value.longValue();
  }

  /** 读取必填正 long 字段；缺失、null、非整数、越界或非正值按上下文拒绝。 */
  public static long requiredPositiveLong(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (!isLong(value) || value.longValue() <= 0) {
      throw new IllegalArgumentException(context + "." + field + " must be a positive integer");
    }
    return value.longValue();
  }

  /** 读取可空非负 long 字段：缺失或 JSON null 返回 null；其他非整数、越界或负值按上下文拒绝。 */
  public static Long nullableNonNegativeLong(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!isLong(value) || value.longValue() < 0) {
      throw new IllegalArgumentException(
          context + "." + field + " must be a non-negative integer or null");
    }
    return value.longValue();
  }

  /** 读取可空正 long 字段：缺失或 JSON null 返回 null；其他非整数、越界或非正值按上下文拒绝。 */
  public static Long nullablePositiveLong(ObjectNode node, String field, String context) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!isLong(value) || value.longValue() <= 0) {
      throw new IllegalArgumentException(
          context + "." + field + " must be a positive integer or null");
    }
    return value.longValue();
  }

  private static boolean isInt(JsonNode value) {
    return value != null && value.isIntegralNumber() && value.canConvertToInt();
  }

  private static boolean isLong(JsonNode value) {
    return value != null && value.isIntegralNumber() && value.canConvertToLong();
  }

  /** 要求字段集合与 expected 完全一致；用于 request/response/model 的精确契约。 */
  public static void requireFields(ObjectNode node, Set<String> expected, String name) {
    requireFields(node, expected, Set.of(), name);
  }

  /** required 必须全部存在，optional 可以缺失；未知字段仍然拒绝。 */
  public static void requireFields(
      ObjectNode node, Set<String> required, Set<String> optional, String name) {
    Set<String> actual = new LinkedHashSet<>();
    node.propertyNames().forEach(actual::add);
    Set<String> allowed = new LinkedHashSet<>(required);
    allowed.addAll(optional);
    if (!actual.containsAll(required) || !allowed.containsAll(actual)) {
      throw new IllegalArgumentException(
          optional.isEmpty()
              ? name + " unexpected fields: " + actual + " (expected " + required + ")"
              : name
                  + " unexpected fields: "
                  + actual
                  + " (expected "
                  + required
                  + ", optional "
                  + optional
                  + ")");
    }
  }

  /** 按枚举 {@code name()} 精确读取值；未知名称回显期望值类别、常量数与原始输入，不猜测大小写或空白。 */
  public static <E extends Enum<E>> E readEnum(Class<E> kind, String name, String context) {
    try {
      return Enum.valueOf(kind, name);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(
          context
              + " must be one of "
              + kind.getEnumConstants().length
              + " "
              + kind.getSimpleName()
              + " values: "
              + name,
          error);
    }
  }

  public static Set<String> orderedSet(String... values) {
    Set<String> set = new LinkedHashSet<>();
    for (String value : values) {
      set.add(value);
    }
    return set;
  }

  /** 按给定比较器排序的不可变列表，用于 enum Set 的 deterministic 输出。 */
  public static <T> List<T> sorted(Set<T> values, Comparator<? super T> comparator) {
    return values.stream().sorted(comparator).toList();
  }

  /**
   * 用给定 mapper 读取 JSON 文本树；数字超出 {@link BigDecimal} 范围时转为 {@link StreamReadException}（保留原始 {@link
   * NumberFormatException} 作为 cause），其余行为与 {@link ObjectMapper#readTree(String)} 一致。
   */
  public static JsonNode readTree(ObjectMapper mapper, String json) {
    return readTree(() -> mapper.readTree(json));
  }

  /** 用给定 mapper 读取 JSON 字节树；数字超出范围时的处理与字符串入口相同。 */
  public static JsonNode readTree(ObjectMapper mapper, byte[] json) {
    return readTree(() -> mapper.readTree(json));
  }

  /** 用给定 reader 读取 JSON 文本树；用于启用树归一 feature 的十进制 reader，数字超出范围时的处理相同。 */
  public static JsonNode readTree(ObjectReader reader, String json) {
    return readTree(() -> reader.readTree(json));
  }

  private static JsonNode readTree(Supplier<JsonNode> reader) {
    try {
      return reader.get();
    } catch (NumberFormatException error) {
      throw new StreamReadException(null, "JSON number is out of range", error);
    }
  }

  /**
   * 以调用方 mapper 序列化节点，失败统一包装为 {@link IllegalStateException}。
   *
   * <p>各 codec 的 mapper 不同（普通树、十进制、canonical 选项），因此这里只统一失败语义而不持有 mapper；固定使用某个共享 mapper 的 {@code
   * JsonValues.write} 与 {@code JsonObjects.write} 各自封装自己的 mapper。
   */
  public static String write(ObjectMapper mapper, JsonNode node, String errorMessage) {
    try {
      return mapper.writeValueAsString(node);
    } catch (JacksonException exception) {
      throw new IllegalStateException(errorMessage, exception);
    }
  }
}
