package fun.fengwk.kkstudio.common.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** {@link JsonCodecSupport} 的字段集合与 object 校验契约：合并后各 codec 共享的唯一实现。 */
class JsonCodecSupportTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private static ObjectNode object(String json) {
    return (ObjectNode) MAPPER.readTree(json);
  }

  @Test
  void scalarReadersKeepFieldPaths() {
    for (ObjectNode node :
        new ObjectNode[] {object("{}"), object("{\"x\":null}"), object("{\"x\":1}")}) {
      rejects("x must be text", () -> JsonCodecSupport.text(node, "x"));
      rejects("args.x must be text", () -> JsonCodecSupport.requiredText(node, "x", "args"));
      rejects("x must be boolean", () -> JsonCodecSupport.bool(node, "x"));
      rejects("args.x must be boolean", () -> JsonCodecSupport.requiredBoolean(node, "x", "args"));
      if (node.hasNonNull("x")) {
        rejects("x must be text or null", () -> JsonCodecSupport.decodeNullableText(node, "x"));
        rejects(
            "args.x must be text or null", () -> JsonCodecSupport.nullableText(node, "x", "args"));
      } else {
        assertNull(JsonCodecSupport.decodeNullableText(node, "x"));
        assertNull(JsonCodecSupport.nullableText(node, "x", "args"));
      }
    }
    ObjectNode valid = object("{\"x\":\"\",\"flag\":true}");
    assertEquals("", JsonCodecSupport.text(valid, "x"));
    assertEquals("", JsonCodecSupport.requiredText(valid, "x", "args"));
    assertEquals("", JsonCodecSupport.decodeNullableText(valid, "x"));
    assertEquals("", JsonCodecSupport.nullableText(valid, "x", "args"));
    assertTrue(JsonCodecSupport.bool(valid, "flag"));
    assertTrue(JsonCodecSupport.requiredBoolean(valid, "flag", "args"));
  }

  @Test
  void nonNegativeLongReadersRejectOverflowBeforeNarrowing() {
    for (String literal : new String[] {"-1", "1.5", "18446744073709551616"}) {
      ObjectNode node = object("{\"x\":" + literal + "}");
      rejects(
          "x must be a non-negative integer", () -> JsonCodecSupport.nonNegativeLong(node, "x"));
      rejects(
          "args.x must be a non-negative integer",
          () -> JsonCodecSupport.requiredNonNegativeLong(node, "x", "args"));
    }
    for (long value : new long[] {0, Long.MAX_VALUE}) {
      ObjectNode node = MAPPER.createObjectNode().put("x", value);
      assertEquals(value, JsonCodecSupport.nonNegativeLong(node, "x"));
      assertEquals(value, JsonCodecSupport.requiredNonNegativeLong(node, "x", "args"));
    }
  }

  private static void rejects(String message, Executable read) {
    assertEquals(message, assertThrows(IllegalArgumentException.class, read).getMessage());
  }

  /** object 同时拒绝 null 与标量/数组，并原样返回 object 节点。 */
  @Test
  void objectRejectsNullAndNonObject() {
    ObjectNode node = MAPPER.createObjectNode().put("a", 1);
    assertSame(node, JsonCodecSupport.object(node, "payload"));

    IllegalArgumentException nullError =
        assertThrows(
            IllegalArgumentException.class, () -> JsonCodecSupport.object(null, "payload"));
    assertEquals("payload must be a JSON object", nullError.getMessage());

    JsonNode array = MAPPER.readTree("[]");
    IllegalArgumentException arrayError =
        assertThrows(
            IllegalArgumentException.class, () -> JsonCodecSupport.object(array, "payload"));
    assertEquals("payload must be a JSON object", arrayError.getMessage());
  }

  /** 十进制读树入口对字符串与字节都把超范围数字转为 JacksonException 并保留 NumberFormatException 作为 cause。 */
  @Test
  void readTreeWrapsOutOfRangeDecimalForTextAndBytes() {
    JsonMapper decimal = JsonValues.strictDecimalBuilder(JsonMapper.builder()).build();
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      String json = "{\"value\":" + literal + "}";
      StreamReadException fromText =
          assertThrows(StreamReadException.class, () -> JsonCodecSupport.readTree(decimal, json));
      assertTrue(fromText.getCause() instanceof NumberFormatException, fromText.toString());
      StreamReadException fromBytes =
          assertThrows(
              StreamReadException.class,
              () -> JsonCodecSupport.readTree(decimal, json.getBytes(StandardCharsets.UTF_8)));
      assertTrue(fromBytes.getCause() instanceof NumberFormatException, fromBytes.toString());
    }
    assertEquals(
        decimal.readTree("{\"value\":1.25}"),
        JsonCodecSupport.readTree(decimal, "{\"value\":1.25}"));
    assertEquals(
        decimal.readTree("{\"value\":1.25}"),
        JsonCodecSupport.readTree(decimal, "{\"value\":1.25}".getBytes(StandardCharsets.UTF_8)));
  }

  /** 精确集合：缺失、未知与两者混合都拒绝；仅字段完全一致时通过。 */
  @Test
  void requireFieldsAcceptsOnlyExactSet() {
    Set<String> expected = JsonCodecSupport.orderedSet("a", "b");
    JsonCodecSupport.requireFields(object("{\"b\":1,\"a\":2}"), expected, "payload");

    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () -> JsonCodecSupport.requireFields(object("{\"a\":1}"), expected, "payload"));
    assertTrue(
        missing.getMessage().startsWith("payload unexpected fields: [a]"), missing.getMessage());

    IllegalArgumentException extra =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                JsonCodecSupport.requireFields(
                    object("{\"a\":1,\"b\":2,\"c\":3}"), expected, "payload"));
    assertTrue(extra.getMessage().contains("(expected [a, b])"), extra.getMessage());
  }

  /** 必填加可选：可选字段可缺失也可出现，未知字段与缺失必填仍然拒绝。 */
  @Test
  void requireFieldsAcceptsRequiredPlusOptional() {
    Set<String> required = JsonCodecSupport.orderedSet("a");
    Set<String> optional = JsonCodecSupport.orderedSet("b");

    JsonCodecSupport.requireFields(object("{\"a\":1}"), required, optional, "payload");
    JsonCodecSupport.requireFields(object("{\"a\":1,\"b\":2}"), required, optional, "payload");

    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                JsonCodecSupport.requireFields(object("{\"b\":2}"), required, optional, "payload"));
    assertTrue(missing.getMessage().contains("optional [b]"), missing.getMessage());

    IllegalArgumentException unknown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                JsonCodecSupport.requireFields(
                    object("{\"a\":1,\"c\":3}"), required, optional, "payload"));
    assertTrue(unknown.getMessage().startsWith("payload unexpected fields: [a, c]"));
  }
}
