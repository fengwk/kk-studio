package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * 工具 schema 与网关工具目录的结构契约。
 *
 * <p>比对基准来自 MiniMax Mavis 网关工具目录（{@code GET /mavis/api/v1/mcp/tools}）导出的 inputSchema，仅去掉说明文字；
 * {@code extract_content_from_websites} 不在当前目录中，不参与该契约比对。
 */
class MavisGatewaySchemaContractTest {

  private static final String GATEWAY_SCHEMA_DIRECTORY =
      "fun/fengwk/kkstudio/plugin/minimaxmavis/gateway-tools/";

  private static final SchemaJsonCodec CODEC = new SchemaJsonCodec();

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** 每个网关目录能力暴露的属性、类型、必填、枚举与数组上限都与网关 Schema 相容。 */
  @ParameterizedTest
  @EnumSource(value = MavisCapability.class, names = "EXTRACT_WEB", mode = EnumSource.Mode.EXCLUDE)
  void schemaMatchesGatewayCatalogContract(MavisCapability capability) throws IOException {
    ObjectNode ours = CODEC.encodeNode(MavisToolDefinitions.load(capability).inputSchema());
    JsonNode gateway = loadGatewaySchema(capability.endpoint());

    compareObject("$", ours, gateway);
  }

  /** 本地枚举合并了多个模型的取值；模型专属限制通过说明传达，不要求本地执行条件校验。 */
  @Test
  void submitVideoDescribesH3Limits() throws IOException {
    var schema = MavisToolDefinitions.load(MavisCapability.SUBMIT_VIDEO).inputSchema();
    JsonNode properties = CODEC.encodeNode(schema).get("properties");
    JsonNode gateway = loadGatewaySchema(MavisCapability.SUBMIT_VIDEO.endpoint());
    JsonNode h3 =
        gateway
            .get("allOf")
            .valueStream()
            .filter(rule -> "MiniMax-H3".equals(rule.at("/if/properties/model/const").textValue()))
            .findFirst()
            .orElseThrow()
            .at("/then/properties");
    assertEquals(4, h3.at("/duration/minimum").intValue());
    assertEquals(15, h3.at("/duration/maximum").intValue());
    assertEquals(Set.of("768P", "2K"), gatewayEnumValues(h3.at("/resolution/enum")));
    assertTrue(gatewayEnumValues(properties.at("/resolution/enum")).contains("480P"));
    assertTrue(
        properties
            .at("/model/description")
            .textValue()
            .contains("MiniMax-H3: 4-15 seconds, 768P or 2K,"));
    assertTrue(
        properties
            .at("/resolution/description")
            .textValue()
            .contains("MiniMax-H3 supports 768P and 2K;"));
    assertTrue(
        properties.at("/duration/description").textValue().contains("MiniMax-H3 accepts 4-15;"));
    for (String field : Set.of("reference_images", "reference_videos", "reference_audios")) {
      assertTrue(
          properties
              .get(field)
              .get("description")
              .textValue()
              .contains("Reference sets are mutually exclusive with keyframe inputs."),
          field);
    }
    String sample =
        """
        {"model":"MiniMax-H3","prompt":"sunset","ratio":"16:9","duration":%d,"resolution":"%s"}
        """;
    InputValidator.validate(sample.formatted(4, "768P"), schema);
    InputValidator.validate(sample.formatted(15, "2K"), schema);
  }

  /** 契约资源逐项存在，防止某个目录端点悄悄缺少基准。 */
  @Test
  void fixturesExistForEveryCatalogEndpoint() {
    for (MavisCapability capability : MavisCapability.values()) {
      if (capability != MavisCapability.EXTRACT_WEB) {
        assertNotNull(
            MavisGatewaySchemaContractTest.class
                .getClassLoader()
                .getResource(GATEWAY_SCHEMA_DIRECTORY + capability.endpoint() + ".json"),
            "missing gateway schema fixture for " + capability.endpoint());
      }
    }
  }

  /** 本地文件、内联数据与网关 provider 选择都不进入模型可见 schema。 */
  @Test
  void schemasDoNotExposeLocalFileOrProviderFields() {
    Set<String> forbidden = Set.of("file", "data", "input_files", "providers");
    for (MavisCapability capability : MavisCapability.values()) {
      ObjectNode schema = CODEC.encodeNode(MavisToolDefinitions.load(capability).inputSchema());
      assertNoForbiddenProperties("$", schema, forbidden);
    }
  }

  private static void assertNoForbiddenProperties(
      String path, JsonNode node, Set<String> forbidden) {
    if (!node.isObject()) {
      return;
    }
    JsonNode properties = node.get("properties");
    if (properties != null && properties.isObject()) {
      for (String property : properties.propertyNames()) {
        assertFalse(forbidden.contains(property), path + "." + property + " must not be exposed");
        assertNoForbiddenProperties(path + "." + property, properties.get(property), forbidden);
      }
    }
    JsonNode items = node.get("items");
    if (items != null) {
      assertNoForbiddenProperties(path + "[]", items, forbidden);
    }
  }

  private static void compareObject(String path, JsonNode ours, JsonNode gateway) {
    assertEquals(
        "object", requiredText(gateway, "type", path + " gateway"), path + " gateway type");
    assertEquals("object", requiredText(ours, "type", path), path + " type");
    JsonNode additional = ours.get("additionalProperties");
    assertTrue(
        additional != null && additional.isBoolean(),
        path + " must declare boolean additionalProperties");
    assertFalse(additional.booleanValue(), path + " additionalProperties must be false");

    JsonNode gatewayProperties = gateway.get("properties");
    assertTrue(
        gatewayProperties != null && gatewayProperties.isObject(), path + " gateway properties");
    JsonNode ourProperties = ours.get("properties");
    assertTrue(ourProperties != null && ourProperties.isObject(), path + " properties");

    Set<String> gatewayRequired = names(gateway.get("required"));
    Set<String> ourRequired = names(ours.get("required"));
    assertTrue(
        ourRequired.containsAll(gatewayRequired),
        path + " required " + ourRequired + " must contain gateway required " + gatewayRequired);

    for (String property : ourProperties.propertyNames()) {
      assertTrue(
          gatewayProperties.has(property),
          path + "." + property + " is not declared by the gateway schema");
      compareElement(
          path + "." + property, ourProperties.get(property), gatewayProperties.get(property));
    }
  }

  private static void compareElement(String path, JsonNode ours, JsonNode gateway) {
    String ourType = requiredText(ours, "type", path);
    String gatewayType = requiredText(gateway, "type", path + " gateway");
    assertEquals(gatewayType, ourType, path + " type must be compatible with the gateway schema");

    JsonNode gatewayEnum = gateway.get("enum");
    JsonNode ourEnum = ours.get("enum");
    if (ourEnum != null) {
      assertTrue(
          gatewayEnum != null && gatewayEnum.isArray(),
          path + " declares an enum that the gateway schema does not declare");
      for (JsonNode value : ourEnum) {
        assertTrue(
            gatewayEnumValues(gatewayEnum).contains(enumLiteral(value)),
            path + " enum value is not offered by the gateway: " + value);
      }
    } else if (gatewayEnum != null && gatewayEnum.isArray()) {
      if ("string".equals(gatewayType)) {
        fail(path + " gateway schema declares an enum that our schema omits");
      }
      // Integer enums cannot be represented by InputSchema; lock their allowed values in the
      // description.
      String description = ours.path("description").textValue();
      assertTrue(description != null && !description.isBlank(), path + " must describe its values");
      for (JsonNode value : gatewayEnum) {
        assertTrue(
            description.contains(enumLiteral(value)),
            path + " description must list the allowed gateway value: " + enumLiteral(value));
      }
    }

    if ("array".equals(ourType)) {
      compareArray(path, ours, gateway);
    } else if ("object".equals(ourType)) {
      compareObject(path, ours, gateway);
    }
  }

  private static void compareArray(String path, JsonNode ours, JsonNode gateway) {
    JsonNode ourItems = ours.get("items");
    JsonNode gatewayItems = gateway.get("items");
    assertTrue(ourItems != null && ourItems.isObject(), path + " items");
    assertTrue(gatewayItems != null && gatewayItems.isObject(), path + " gateway items");
    JsonNode ourMaxItems = ours.get("maxItems");
    JsonNode gatewayMaxItems = gateway.get("maxItems");
    assertNotNull(ourMaxItems, path + " must declare maxItems");
    if (gatewayMaxItems != null) {
      assertEquals(
          gatewayMaxItems.intValue(),
          ourMaxItems.intValue(),
          path + " maxItems must match the gateway bound");
    } else {
      assertEquals(
          expectedMissingMaxItems(path),
          ourMaxItems.intValue(),
          path + " maxItems must use the local bound");
    }
    compareElement(path + "[]", ourItems, gatewayItems);
  }

  private static int expectedMissingMaxItems(String path) {
    return path.endsWith(".input_urls") ? 4 : 10;
  }

  private static Set<String> names(JsonNode array) {
    if (array == null || array.isNull()) {
      return Set.of();
    }
    assertTrue(array.isArray(), "required must be an array");
    Set<String> names = new HashSet<>();
    for (JsonNode entry : array) {
      names.add(entry.textValue());
    }
    return names;
  }

  private static Set<String> gatewayEnumValues(JsonNode array) {
    Set<String> values = new HashSet<>();
    for (JsonNode entry : array) {
      values.add(enumLiteral(entry));
    }
    return values;
  }

  private static String enumLiteral(JsonNode value) {
    if (value.isTextual()) {
      return value.textValue();
    }
    return value.toString();
  }

  private static String requiredText(JsonNode node, String field, String context) {
    JsonNode value = node.get(field);
    assertTrue(value != null && value.isTextual(), context + " must declare " + field);
    return value.textValue();
  }

  private static JsonNode loadGatewaySchema(String endpoint) throws IOException {
    String resource = GATEWAY_SCHEMA_DIRECTORY + endpoint + ".json";
    try (InputStream stream =
        MavisGatewaySchemaContractTest.class.getClassLoader().getResourceAsStream(resource)) {
      if (stream == null) {
        throw new IllegalStateException("missing gateway schema fixture: " + resource);
      }
      return MAPPER.readTree(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
