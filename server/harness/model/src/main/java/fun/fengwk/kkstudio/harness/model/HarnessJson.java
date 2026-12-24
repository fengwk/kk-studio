package fun.fengwk.kkstudio.harness.model;

import static fun.fengwk.kkstudio.common.json.JsonValues.strictBuilder;
import static fun.fengwk.kkstudio.common.json.JsonValues.strictDecimalBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.TreeSet;

/**
 * Harness 共用的 JSON 读取器。
 *
 * <p>普通树、十进制精度和 canonical 选项分别保持原有数值语义；调用方不得改变其配置。{@link #LENIENT_DECIMAL} 只用于读取 上游错误正文及用于推导事件名的原生
 * SSE payload，不用于持久化或回放的业务解码。
 */
public final class HarnessJson {

  public static final ObjectMapper STRICT = strictBuilder(JsonMapper.builder()).build();

  public static final ObjectMapper STRICT_DECIMAL =
      strictDecimalBuilder(JsonMapper.builder()).build();

  /** 保留十进制精度，允许重复键，其余语法检查沿用 Jackson 默认配置。 */
  public static final ObjectMapper LENIENT_DECIMAL =
      JsonMapper.builder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  public static final ObjectMapper STRICT_CANONICAL =
      strictDecimalBuilder(JsonMapper.builder())
          .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
          .build();

  public static final ObjectMapper STRICT_OPTIONS =
      strictDecimalBuilder(JsonMapper.builder())
          .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
          .enable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
          .build();

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private HarnessJson() {}

  /**
   * Returns a tree whose object keys are sorted recursively; array order and scalar values stay
   * unchanged.
   */
  public static JsonNode canonicalTree(JsonNode node) {
    if (node.isObject()) {
      ObjectNode source = (ObjectNode) node;
      ObjectNode sorted = NODES.objectNode();
      TreeSet<String> keys = new TreeSet<>();
      Iterator<String> iterator = source.propertyNames().iterator();
      while (iterator.hasNext()) {
        keys.add(iterator.next());
      }
      for (String key : keys) {
        sorted.set(key, canonicalTree(source.get(key)));
      }
      return sorted;
    }
    if (node.isArray()) {
      ArrayNode source = (ArrayNode) node;
      ArrayNode normalized = NODES.arrayNode();
      for (JsonNode child : source) {
        normalized.add(canonicalTree(child));
      }
      return normalized;
    }
    return node;
  }
}
