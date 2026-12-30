package fun.fengwk.kkstudio.common.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.json.JsonValues;

import java.util.Optional;

/** U+0000 替换与位置定位：无 NUL 保持原值，JSON 树值、键、嵌套数组都按 U+FFFD 替换。 */
class NullCharactersTest {

  @Test
  void rejectsCollidingKeysInEitherOrder() {
    for (String first : new String[] {"a\0", "a\uFFFD"}) {
      var object = JsonNodeFactory.instance.objectNode();
      object.put(first, 1).put(first.endsWith("\0") ? "a\uFFFD" : "a\0", 2);
      assertThrows(IllegalArgumentException.class, () -> NullCharacters.replace(object));
    }
  }

  @Test
  void replacesNulInTextAndKeepsCleanTextIdentity() {
    String clean = "a\uFFFDb";
    assertSame(clean, NullCharacters.replace(clean));
    assertEquals("a\uFFFDb", NullCharacters.replace("a\u0000b"));
    assertEquals("a\uFFFDb\uFFFDc", NullCharacters.replace("a\u0000b\u0000c"));
  }

  @Test
  void replacesNestedJsonValuesAndKeysWithoutChangingCleanTree() {
    var nodes = JsonNodeFactory.instance;
    JsonNode clean =
        nodes
            .objectNode()
            .set("text", nodes.stringNode("ok"))
            .set("items", nodes.arrayNode().add("a\uFFFDb"));
    assertSame(clean, NullCharacters.replace(clean));

    JsonNode withNul =
        nodes
            .objectNode()
            .set("text", nodes.stringNode("a\u0000b"))
            .set("n\u0000k", nodes.stringNode("v"))
            .set(
                "items",
                nodes
                    .arrayNode()
                    .add(nodes.stringNode("x"))
                    .add(nodes.objectNode().set("deep", nodes.stringNode("c\u0000d"))));
    JsonNode replaced = NullCharacters.replace(withNul);
    assertTrue(replaced.has("text"));
    assertEquals("a\uFFFDb", replaced.path("text").stringValue());
    assertEquals("v", replaced.path("n\uFFFDk").stringValue());
    assertEquals("c\uFFFDd", replaced.path("items").path(1).path("deep").stringValue());
  }

  @Test
  void preservesFieldsBeforeAfterAndAroundNulInObjectsAndKeys() {
    var nodes = JsonNodeFactory.instance;
    JsonNode input =
        nodes
            .objectNode()
            .set("before", nodes.stringNode("ok"))
            .set("nul", nodes.stringNode("a\u0000b"))
            .set("after", nodes.stringNode("end"))
            .set(
                "nested",
                nodes
                    .objectNode()
                    .set("left", nodes.stringNode("1"))
                    .set("middle", nodes.stringNode("b\u0000c"))
                    .set("right", nodes.stringNode("2")))
            .set("key\u0000name", nodes.stringNode("v"))
            .set("tail", nodes.stringNode("z"));
    String replaced = JsonValues.write(NullCharacters.replace(input));
    assertEquals(
        "{\"before\":\"ok\",\"nul\":\"a\uFFFDb\",\"after\":\"end\","
            + "\"nested\":{\"left\":\"1\",\"middle\":\"b\uFFFDc\",\"right\":\"2\"},"
            + "\"key�name\":\"v\",\"tail\":\"z\"}",
        replaced);
  }

  @Test
  void reportsFirstNullPathWithValidationStylePaths() {
    var nodes = JsonNodeFactory.instance;
    assertEquals(Optional.empty(), NullCharacters.firstNullPath(nodes.stringNode("ok")));
    assertEquals(Optional.of(""), NullCharacters.firstNullPath(nodes.stringNode("a\u0000b")));
    JsonNode nested =
        nodes
            .objectNode()
            .set("ok", nodes.stringNode("clean"))
            .set("answers", nodes.arrayNode().add(nodes.arrayNode().add("fine").add("a\u0000b")))
            .set("later", nodes.stringNode("x\u0000y"));
    assertEquals(Optional.of("answers[0][1]"), NullCharacters.firstNullPath(nested));
    assertEquals(
        Optional.of("bad\u0000key"),
        NullCharacters.firstNullPath(
            nodes.objectNode().set("bad\u0000key", nodes.stringNode("v"))));
  }
}
