package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Item;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Rows;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;

class ExecutionThreadPageTest {
  @Test
  void maximumAroundWindowRetainsAnchorAndBothSidesWithinByteLimit() {
    var json = new ObjectMapper();
    int limit = ExecutionThreadPage.limit(Map.of("--limit", "100"));
    int chars = ExecutionThreadPage.historyChars(true, true, limit);
    // 模拟 history 查询的 left(text.body, :chars)，每个控制字符 JSON 转义后占六字节。
    String body = "\u0001".repeat(4096);
    String text = body.substring(0, chars);
    assertTrue(!text.isEmpty());
    var rows = new ArrayList<Item>();
    for (int i = 0; i < 100; i++) {
      rows.add(
          new Item(
              Long.MAX_VALUE,
              Long.MAX_VALUE - i,
              "ASSISTANT_ABORTED",
              "ASSISTANT",
              null,
              text,
              true));
    }
    String result =
        ExecutionThreadPage.render(json, new Rows(true, false, true, rows), limit, true)
            .getResultJson();
    assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= 32 * 1024);
    var items = json.readTree(result).required("items");
    assertEquals(100, items.size());
    for (int i = 0; i < 100; i++) {
      assertEquals(
          Long.toString(Long.MAX_VALUE - i), items.get(99 - i).required("entryId").asString());
    }
    assertEquals(text, items.get(49).required("text").asString());
  }
}
