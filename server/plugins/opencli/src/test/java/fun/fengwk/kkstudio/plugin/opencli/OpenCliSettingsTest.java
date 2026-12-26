package fun.fengwk.kkstudio.plugin.opencli;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.LongFunction;

/** OpenCLI 配置解析与范围约束。 */
class OpenCliSettingsTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @Test
  void defaultValuesMatchBaseline() {
    // 默认值来自真实 schema：本断言是默认值与契约基线一致性的唯一出处。
    OpenCliSettings s = OpenCliTestSettings.defaults();
    assertFalse(s.enabled());
    assertNull(s.baseUrl());
    assertEquals(5000L, s.connectTimeoutMillis());
    assertEquals(120000L, s.requestTimeoutMillis());
    assertEquals(130000L, s.longPollTimeoutMillis());
  }

  @Test
  void validConfigurationsPass() {
    OpenCliSettings settings =
        new OpenCliSettings(true, "https://hub.example.com", 10000L, 60000L, 150000L);

    assertTrue(settings.enabled());
    assertEquals("https://hub.example.com", settings.baseUrl());
    assertEquals(10000L, settings.connectTimeoutMillis());
  }

  @Test
  void baseUrlValidation() {
    assertThatThrownBy(() -> create(true, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("baseUrl is required when opencli is enabled");

    for (String invalidUrl :
        List.of(
            " https://hub.example.com ",
            "https://hub.example.com/api",
            "https://user:pass@hub.example.com",
            "ftp://hub.example.com",
            "http://invalid host",
            "http://proxy:0",
            "http://proxy:65536",
            "http://proxy:-5")) {
      IllegalArgumentException error =
          assertThrows(IllegalArgumentException.class, () -> create(false, invalidUrl));
      assertNull(error.getCause());
    }

    for (String validUrl :
        List.of(
            "https://hub.example.com/",
            "http://proxy:1",
            "http://127.0.0.1:65535",
            "http://localhost:8080")) {
      assertEquals(validUrl, create(false, validUrl).baseUrl());
    }
  }

  @Test
  void rootNumericBoundsValidation() {
    assertBound(1L, 120000L, "connectTimeoutMillis", v -> withRootField(v, 0));
    assertBound(1000L, 1800000L, "requestTimeoutMillis", v -> withRootField(v, 1));
    assertBound(121000L, 600000L, "longPollTimeoutMillis", v -> withRootField(v, 2));
  }

  @Test
  void parseJsonSuccess() {
    ObjectNode node = defaultJsonNode();
    node.put("enabled", true)
        .put("baseUrl", "https://hub.kkstudio.fun")
        .put("connectTimeoutMillis", 6000L);

    OpenCliSettings settings = OpenCliSettings.parse(node.toString());
    assertTrue(settings.enabled());
    assertEquals("https://hub.kkstudio.fun", settings.baseUrl());
    assertEquals(6000L, settings.connectTimeoutMillis());

    OpenCliSettings defaultResolved = OpenCliSettings.parse(defaultJsonNode().toString());
    assertFalse(defaultResolved.enabled());
    assertNull(defaultResolved.baseUrl());
  }

  @Test
  void parseJsonFailures() {
    for (String badInput : List.of("", "   ", "null", "{invalid json", "{bad: true} 123")) {
      assertParseMalformed(badInput);
    }
    assertParseMalformed(null);

    ObjectNode leakNode = defaultJsonNode().put("apiKey", "sk-super-secret-key-do-not-leak");
    IllegalArgumentException secretEx =
        assertThrows(
            IllegalArgumentException.class, () -> OpenCliSettings.parse(leakNode.toString()));
    assertEquals(
        "Invalid OpenCLI plugin configuration: malformed configuration payload",
        secretEx.getMessage());
    assertNull(secretEx.getCause());
    assertFalse(secretEx.getMessage().contains("sk-super-secret-key-do-not-leak"));

    ObjectNode nullPrimNode = defaultJsonNode();
    nullPrimNode.putNull("connectTimeoutMillis");
    assertParseMalformed(nullPrimNode.toString());

    assertParseMalformed(defaultJsonNode().put("connectTimeoutMillis", "5000").toString());
    assertParseMalformed(defaultJsonNode().put("enabled", 1).toString());
    assertParseMalformed(defaultJsonNode().put("connectTimeoutMillis", 5000.5).toString());
    assertParseMalformed(defaultJsonNode().put("enabled", true).toString());
  }

  private static void assertParseMalformed(String json) {
    assertThatThrownBy(() -> OpenCliSettings.parse(json))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid OpenCLI plugin configuration: malformed configuration payload")
        .hasNoCause();
  }

  private static OpenCliSettings create(boolean enabled, String url, long... v) {
    return new OpenCliSettings(
        enabled,
        url,
        v.length > 0 ? v[0] : 5000L,
        v.length > 1 ? v[1] : 120000L,
        v.length > 2 ? v[2] : 130000L);
  }

  private static OpenCliSettings withRootField(long val, int index) {
    long[] v = new long[] {5000L, 120000L, 130000L};
    v[index] = val;
    return create(false, null, v);
  }

  private static void assertBound(long min, long max, String fieldName, LongFunction<?> factory) {
    assertThatThrownBy(() -> factory.apply(min - 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(fieldName + " must be between " + min + " and " + max);
    assertThatThrownBy(() -> factory.apply(max + 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(fieldName + " must be between " + min + " and " + max);
    assertDoesNotThrow(() -> factory.apply(min));
    assertDoesNotThrow(() -> factory.apply(max));
  }

  private static ObjectNode defaultJsonNode() {
    try {
      String defaults = OpenCliPlugin.CONFIGURATION_SCHEMA.resolveValues("{}");
      return (ObjectNode) MAPPER.readTree(defaults);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
