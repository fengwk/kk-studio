package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.*;

class LocalStepDecoderTest {
  @Test
  void everyFrameRejectsUnknownAndMissingFields() {
    var fixtures =
        Map.ofEntries(
            Map.entry(
                "session",
                "\"nativeSessionId\":\"s\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":true}"),
            Map.entry("text", "\"step\":1,\"text\":\"x\""),
            Map.entry("thinking", "\"step\":1,\"text\":\"h\""),
            Map.entry(
                "tool",
                "\"step\":1,\"callId\":\"c\",\"state\":\"ended\",\"tool\":\"t\",\"action\":{\"kind\":\"edit_file\",\"target\":\"a\",\"paths\":[\"a\"],\"command\":\"c\",\"description\":\"d\"},\"input\":\"x\",\"inputTruncated\":true,\"result\":\"failed\",\"exitCode\":-1,\"output\":{\"text\":\"x\",\"images\":0,\"truncated\":false,\"bytes\":1},\"fileChanges\":[{\"path\":\"a\",\"status\":\"modified\"}]"),
            Map.entry(
                "step",
                "\"step\":1,\"continues\":false,\"decodeMillis\":0,\"truncated\":true,\"usage\":{\"input\":0,\"output\":1,\"cacheRead\":0,\"cacheWrite\":0,\"reasoning\":1},\"context\":{\"tokens\":1},\"cost\":{\"amount\":\"1.2\",\"currency\":\"USD\"}"),
            Map.entry(
                "job",
                "\"job\":{\"jobId\":\"j\",\"kind\":\"SHELL\",\"status\":\"COMPLETED\",\"title\":\"job\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":false,\"turns\":0,\"toolCalls\":1}"),
            Map.entry("input", "\"requestId\":\"r\""),
            Map.entry("waiting", "\"jobs\":1"),
            Map.entry("resumed", ""),
            Map.entry("compaction", "\"trigger\":\"native\""),
            Map.entry(
                "question",
                "\"requestId\":\"q\",\"question\":{\"questions\":[{\"id\":\"q\",\"question\":\"choose\",\"header\":\"h\",\"options\":[{\"label\":\"a\",\"description\":\"d\"}],\"multiSelect\":false,\"allowOther\":true,\"secret\":false}]}"),
            Map.entry(
                "approval",
                "\"requestId\":\"a\",\"callId\":\"c\",\"tool\":\"Bash\",\"action\":{\"kind\":\"run_command\",\"command\":\"ls\"},\"input\":\"ls\",\"inputTruncated\":true,\"reason\":\"r\",\"subagent\":true"),
            Map.entry(
                "subagent",
                "\"subagentId\":\"s\",\"parentId\":\"p\",\"callId\":\"c\",\"title\":\"t\",\"status\":\"RUNNING\",\"truncated\":true"),
            Map.entry(
                "subagent_item",
                "\"subagentId\":\"s\",\"index\":0,\"kind\":\"tool\",\"tool\":{\"callId\":\"c\",\"tool\":\"Bash\",\"state\":\"ended\",\"action\":{\"kind\":\"run_command\"},\"input\":\"ls\",\"inputTruncated\":true,\"result\":\"ok\",\"output\":{\"text\":\"a\",\"truncated\":false,\"bytes\":1,\"images\":0},\"exitCode\":0,\"fileChanges\":[{\"path\":\"a\",\"status\":\"modified\"}]}"),
            Map.entry("subagent_dropped", "\"subagentId\":\"s\""),
            Map.entry("approval_closed", "\"requestId\":\"a\",\"outcome\":\"withdrawn\""),
            Map.entry(
                "ended",
                "\"outcome\":{\"kind\":\"completed\",\"code\":\"ok\",\"message\":\"done\"}"));
    for (var entry : fixtures.entrySet()) {
      var root =
          (ObjectNode)
              HarnessJson.STRICT_DECIMAL.readTree(
                  LocalStepProjectorTest.json(entry.getKey(), 1, entry.getValue()));
      assertDoesNotThrow(() -> LocalStepProtocol.decode(root.toString()), entry.getKey());
      var unknown = root.deepCopy();
      unknown.put("extra", true);
      invalid(unknown);
      var missing = root.deepCopy();
      missing.remove("streamEpoch");
      invalid(missing);
      mutate(root);
    }
  }

  private static void invalid(ObjectNode node) {
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () -> LocalStepProtocol.decode(node.toString()),
        node.toString());
  }

  private static void mutate(ObjectNode root) {
    // Each declared field must reject null and a value of the wrong JSON type, recursively.
    walk(root, root);
  }

  private static void walk(ObjectNode root, ObjectNode node) {
    for (String key : new ArrayList<>(node.propertyNames())) {
      var value = node.get(key);
      node.putNull(key);
      invalid(root);
      node.set(key, value);
      if (value.isString()) {
        node.put(key, true);
        invalid(root);
      } else if (value.isBoolean()) {
        node.put(key, "false");
        invalid(root);
      } else if (value.isNumber()) {
        node.put(key, "1");
        invalid(root);
      } else {
        node.put(key, 1);
        invalid(root);
      }
      node.set(key, value);
      if (value.isObject()) {
        walk(root, (ObjectNode) value);
      }
      if (value.isArray()) {
        for (var item : value) {
          if (item.isObject()) {
            walk(root, (ObjectNode) item);
          }
        }
      }
    }
  }

  @Test
  void subagentItemCarriesOnlyTheContentOfItsKind() {
    String tool =
        "\"tool\":{\"callId\":\"c\",\"tool\":\"Bash\",\"state\":\"started\",\"action\":{\"kind\":\"other\"}}";
    String item = "\"subagentId\":\"s\",\"index\":0,\"kind\":";
    assertDoesNotThrow(
        () -> LocalStepProjectorTest.frame("subagent_item", 2, item + "\"text\",\"text\":\"x\""));
    for (String fields :
        List.of(
            "\"text\"",
            "\"tool\"",
            "\"text\"," + tool,
            "\"tool\",\"text\":\"x\"",
            "\"tool\",\"text\":\"x\"," + tool)) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProjectorTest.frame("subagent_item", 2, item + fields),
          fields);
    }
  }

  @Test
  void enumsLimitsAndTimestamps() {
    // Metrics uses JavaScript String(number), which emits exponents for small native costs.
    var tiny =
        (LocalStepFrame.Step)
            LocalStepProjectorTest.frame(
                "step",
                2,
                "\"step\":1,\"continues\":false,\"cost\":{\"amount\":\"1e-7\",\"currency\":\"USD\"}");
    assertEquals("1e-7", tiny.cost().amount());
    for (String fields :
        List.of(
            "\"step\":1,\"callId\":\"c\",\"state\":\"bad\",\"tool\":\"t\",\"action\":{\"kind\":\"other\"}",
            "\"step\":1,\"callId\":\"c\",\"state\":\"ended\",\"tool\":\"t\",\"action\":{\"kind\":\"bad\"}")) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProjectorTest.frame("tool", 2, fields));
    }
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () ->
            LocalStepProjectorTest.frame(
                "text", 2, "\"step\":1,\"text\":\"" + "界".repeat(5462) + "\""));
    for (String amount : List.of("-1", "NaN", "1.2.3", "1e1000", "9".repeat(33))) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () ->
              LocalStepProjectorTest.frame(
                  "step",
                  2,
                  "\"step\":1,\"continues\":false,\"cost\":{\"amount\":\""
                      + amount
                      + "\",\"currency\":\"USD\"}"));
    }
  }

  /** The decoder accepts only values that history can store unchanged. */
  @Test
  void namesAndUsageStayWithinHistoryLimits() {
    String tool =
        "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"%s\",\"action\":{\"kind\":\"other\"}";
    String trigger = "\"trigger\":\"%s\"";
    String usage =
        "\"step\":1,\"continues\":false,\"usage\":{\"input\":0,\"output\":2,\"cacheRead\":0,\"cacheWrite\":0,\"reasoning\":%s}";
    assertDoesNotThrow(
        () -> LocalStepProjectorTest.frame("tool", 2, tool.formatted("t".repeat(256))));
    assertDoesNotThrow(
        () -> LocalStepProjectorTest.frame("compaction", 2, trigger.formatted("t".repeat(64))));
    assertDoesNotThrow(() -> LocalStepProjectorTest.frame("step", 2, usage.formatted("2")));
    for (String name : List.of("t".repeat(257), " t", "t\\n", "")) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProjectorTest.frame("tool", 2, tool.formatted(name)),
          name);
    }
    for (String name : List.of("t".repeat(65), " t", "")) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> LocalStepProjectorTest.frame("compaction", 2, trigger.formatted(name)),
          name);
    }
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () -> LocalStepProjectorTest.frame("step", 2, usage.formatted("3")));
  }
}
