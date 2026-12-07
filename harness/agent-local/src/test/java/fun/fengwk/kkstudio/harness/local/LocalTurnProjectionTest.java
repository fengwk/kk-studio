package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.util.List;

class LocalTurnProjectionTest {

  @Test
  void completedAssistantTextLargerThanPreviousProjectionLimitRemainsComplete() {
    String text = "x".repeat(300 * 1024);
    String checkpoint = LocalTurnProjection.runtimeEvent(null, textEvent(text));

    assertFalse(checkpoint.contains("overflow"));
    List<?> contents = LocalTurnProjection.outputContents(checkpoint);
    assertEquals(text, ((TextMessageContent) contents.get(0)).text());
    var result = LocalTurnProjection.terminal(checkpoint, completed(), false, false);
    assertEquals("SUCCEEDED", result.status());
    var assistant = (MessagePayload) result.beforeEnd().get(0);
    assertEquals(text, ((TextMessageContent) assistant.message().contents().get(0)).text());
  }

  @Test
  void reportsAnActualGapWithTheCommittedTextPrefix() {
    String checkpoint = LocalTurnProjection.runtimeEvent(null, textEvent("committed prefix"));
    var result = LocalTurnProjection.terminal(checkpoint, completed(), true, false);
    var failure = (AssistantErrorPayload) result.beforeEnd().getFirst();
    assertEquals("FAILED", result.status());
    assertEquals("HISTORY_GAP", failure.error().code());
    assertTrue(failure.error().message().endsWith("committed prefix"));
  }

  @Test
  void compactSuccessRequiresItsOwnCompletedTerminal() {
    assertEquals("FAILED", LocalTurnProjection.terminal(null, completed(), false, true).status());
    String compacted = "{\"type\":\"compact_ended\",\"outcome\":{\"kind\":\"completed\"}}";
    var result = LocalTurnProjection.terminal(null, compacted, false, true);
    assertEquals("SUCCEEDED", result.status());
    assertEquals(
        List.of(new NativeCompactionPayload("manual", null, null, null, null, null, null, null)),
        result.beforeEnd());
    assertEquals("FAILED", LocalTurnProjection.terminal(null, compacted, false, false).status());
    assertEquals(
        "FAILED",
        LocalTurnProjection.terminal(
                null, compacted.replace("completed", "unconfirmed"), false, true)
            .status());
    assertEquals(
        "CANCELLED",
        LocalTurnProjection.terminal(null, compacted.replace("completed", "aborted"), false, true)
            .status());
  }

  @Test
  void retainsHundredsOfCallsAndBoundsTheirSharedPreviewBudget() {
    String checkpoint = null;
    for (int i = 0; i < 600; i++) {
      checkpoint =
          LocalTurnProjection.runtimeEvent(
              checkpoint, toolEvent("tool_call_started", i, "Read", ""));
      checkpoint = LocalTurnProjection.runtimeEvent(checkpoint, endedEvent(i, "z".repeat(1024)));
    }

    var result = LocalTurnProjection.terminal(checkpoint, completed(), false, false);
    assertEquals("SUCCEEDED", result.status());
    var assistant = (MessagePayload) result.beforeEnd().get(0);
    assertEquals(512, assistant.nativeToolCalls().size());
    long previewBytes =
        assistant.nativeToolCalls().stream()
            .map(call -> call.output() == null ? "" : call.output())
            .mapToLong(output -> output.chars().filter(character -> character == 'z').count())
            .sum();
    assertEquals(256 * 1024, previewBytes);
    assertTrue(assistant.nativeToolCalls().getLast().output().contains("\"truncated\":true"));
    assertTrue(
        assistant.nativeToolCalls().stream().allMatch(call -> call.toolName().equals("Read")));
    assertNotNull(checkpoint);
    assertTrue(checkpoint.contains("\"omittedToolCalls\":88"));
  }

  private static String textEvent(String text) {
    return "{\"type\":\"event\",\"event\":{\"kind\":\"text_delta\",\"agentPath\":[],\"text\":\""
        + text
        + "\"}}";
  }

  private static String toolEvent(String kind, int id, String tool, String input) {
    return "{\"type\":\"event\",\"event\":{\"kind\":\""
        + kind
        + "\",\"agentPath\":[],\"callId\":\"c"
        + id
        + "\",\"tool\":\""
        + tool
        + "\",\"input\":\""
        + input
        + "\"}}";
  }

  private static String endedEvent(int id, String output) {
    return "{\"type\":\"event\",\"event\":{\"kind\":\"tool_call_ended\",\"agentPath\":[],\"callId\":\"c"
        + id
        + "\",\"result\":\"success\",\"content\":{\"text\":\""
        + output
        + "\",\"images\":1,\"other\":0,\"truncated\":false}}}";
  }

  private static String completed() {
    return "{\"type\":\"turn_ended\",\"outcome\":{\"kind\":\"completed\"}}";
  }
}
