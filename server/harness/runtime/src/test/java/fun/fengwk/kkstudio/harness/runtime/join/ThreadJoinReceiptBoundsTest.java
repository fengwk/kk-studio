package fun.fengwk.kkstudio.harness.runtime.join;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

class ThreadJoinReceiptBoundsTest {
  @Test
  void preservesUtf8PrefixAndIncludesMarkerWithinBudget() {
    String text = "界".repeat(10000);
    String result = ThreadJoinCompletion.bounded(text);
    assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= 16384);
    assertTrue(result.endsWith("[truncated]"));
    assertFalse(result.contains("\ufffd"));
    assertTrue(result.startsWith("界界"));
    assertEquals("x".repeat(16384), ThreadJoinCompletion.bounded("x".repeat(16384)));
    assertNull(ThreadJoinCompletion.bounded(null));
  }
}
