package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 函数工具参数 schema 的 OpenAI Responses strict 归一化。
 *
 * <p>strict 工具要求每个 object 节点显式声明 {@code required} 并给出 {@code additionalProperties: false}；同时 strict
 * 工具 必须把 {@code properties} 的每个 key 都列入 {@code required}。因此“可选属性”只能靠类型允许 null 来表达：仅在源 schema
 * 确实把某属性排除在 {@code required} 之外（即该属性本身允许缺省）、且它当前不允许 null 时，才把它改写为 {@code anyOf: [原 schema, {"type":
 * "null"}]}；本来就是必填、或本来就允许 null 的属性保持原 schema 不变，不引入任何额外语义。
 *
 * <p>归一化只作用于新建的深拷贝节点树，调用方共享的 schema 原样不变。
 */
final class OpenAiResponsesStrictSchema {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private OpenAiResponsesStrictSchema() {}

  /** 返回 strict 形态的深拷贝；输入节点绝不被修改。 */
  static ObjectNode normalize(ObjectNode schema) {
    ObjectNode copy = schema.deepCopy();
    normalizeNode(copy);
    return copy;
  }

  private static final List<String> SCHEMA_FIELDS =
      List.of(
          "items",
          "additionalProperties",
          "additionalItems",
          "contains",
          "propertyNames",
          "unevaluatedItems",
          "unevaluatedProperties",
          "not",
          "if",
          "then",
          "else");

  private static final List<String> SCHEMA_ARRAY_FIELDS =
      List.of("anyOf", "oneOf", "allOf", "prefixItems");

  private static final List<String> SCHEMA_MAP_FIELDS =
      List.of("properties", "$defs", "definitions", "patternProperties", "dependentSchemas");

  private static void normalizeNode(JsonNode node) {
    if (node == null || node.isNull() || !node.isObject()) {
      return;
    }
    ObjectNode object = (ObjectNode) node;
    if (isObjectSchema(object)) {
      normalizeObjectSchema(object);
      return;
    }
    walkSchemaLocations(object);
  }

  /** 只进入嵌套 schema 位置；default、enum、const 等字面量不递归。 */
  private static void walkSchemaLocations(ObjectNode object) {
    walkSchemaLocations(object, false);
  }

  private static void walkSchemaLocations(ObjectNode object, boolean skipProperties) {
    for (String field : SCHEMA_FIELDS) {
      JsonNode child = object.get(field);
      if (child != null && !child.isBoolean()) {
        normalizeNode(child);
      }
    }
    for (String field : SCHEMA_ARRAY_FIELDS) {
      JsonNode child = object.get(field);
      if (child != null && child.isArray()) {
        child.forEach(OpenAiResponsesStrictSchema::normalizeNode);
      }
    }
    for (String field : SCHEMA_MAP_FIELDS) {
      if (skipProperties && "properties".equals(field)) {
        continue;
      }
      JsonNode child = object.get(field);
      if (child != null && child.isObject()) {
        child.forEach(OpenAiResponsesStrictSchema::normalizeNode);
      }
    }
  }

  private static boolean isObjectSchema(ObjectNode node) {
    return "object".equals(node.path("type").asString("")) || node.has("properties");
  }

  private static void normalizeObjectSchema(ObjectNode object) {
    JsonNode propertiesNode = object.get("properties");
    ObjectNode properties =
        propertiesNode != null && propertiesNode.isObject() ? (ObjectNode) propertiesNode : null;
    Set<String> declaredRequired = declaredRequired(object);
    List<String> propertyNames = new ArrayList<>();
    if (properties != null) {
      propertyNames.addAll(properties.propertyNames());
    }
    for (String name : propertyNames) {
      JsonNode property = properties.get(name);
      normalizeNode(property);
      if (!declaredRequired.contains(name) && !allowsNull(property)) {
        ObjectNode nullable = NODES.objectNode();
        ArrayNode anyOf = nullable.putArray("anyOf");
        anyOf.add(property);
        anyOf.addObject().put("type", "null");
        properties.set(name, nullable);
      }
    }
    ArrayNode required = object.putArray("required");
    propertyNames.forEach(required::add);
    object.put("additionalProperties", false);
    walkSchemaLocations(object, true);
  }

  /** 读取源 schema 显式声明的 required；非字符串元素忽略，缺省即视为没有任何必填属性。 */
  private static Set<String> declaredRequired(ObjectNode object) {
    JsonNode requiredNode = object.get("required");
    Set<String> required = new HashSet<>();
    if (requiredNode != null && requiredNode.isArray()) {
      for (JsonNode entry : requiredNode) {
        if (entry.isString()) {
          required.add(entry.stringValue());
        }
      }
    }
    return required;
  }

  /**
   * 属性是否已经明确允许 null。只承认 {@code type:"null"}、类型数组中的 null，以及 anyOf 中的 null；oneOf 与 allOf 不按 any
   * 语义推断，避免把不能缺省的组合误判成已可空。
   */
  private static boolean allowsNull(JsonNode property) {
    if (property == null || !property.isObject()) {
      return false;
    }
    JsonNode enumeration = property.get("enum");
    if (enumeration != null && !enumeration.values().stream().anyMatch(JsonNode::isNull)) {
      return false;
    }
    JsonNode type = property.get("type");
    if (type != null && !explicitTypeAllowsNull(type)) {
      return false;
    }
    if (explicitTypeAllowsNull(type)) {
      return true;
    }
    JsonNode anyOf = property.get("anyOf");
    if (anyOf != null && anyOf.isArray()) {
      for (JsonNode variant : anyOf) {
        if (allowsNull(variant)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean explicitTypeAllowsNull(JsonNode type) {
    if (type == null) {
      return false;
    }
    if (type.isString()) {
      return "null".equals(type.stringValue());
    }
    if (!type.isArray()) {
      return false;
    }
    for (JsonNode variant : type) {
      if (variant.isString() && "null".equals(variant.stringValue())) {
        return true;
      }
    }
    return false;
  }
}
