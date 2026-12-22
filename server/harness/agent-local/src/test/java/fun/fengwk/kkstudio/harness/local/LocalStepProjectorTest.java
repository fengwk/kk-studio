package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.*;

import java.util.*;

class LocalStepProjectorTest {
  private static final UUID EXECUTION = new UUID(0, 1);

  static String json(String type, long seq, String fields) {
    return "{\"type\":\""
        + type
        + "\",\"streamEpoch\":\"e\",\"seq\":"
        + seq
        + (fields.isEmpty() ? "" : "," + fields)
        + "}";
  }

  static LocalStepFrame frame(String type, long seq, String fields) {
    return LocalStepProtocol.decode(json(type, seq, fields));
  }

  static LocalStepFrame session() {
    return frame(
        "session",
        1,
        "\"nativeSessionId\":\"s\",\"capabilities\":{\"answer\":true,\"steer\":true,\"compact\":false,\"stopJob\":false}");
  }

  static LocalStepCheckpoint start() {
    return new LocalStepProjector(EXECUTION, "pi")
        .apply(LocalStepCheckpoint.initial(), session())
        .checkpoint();
  }

  @Test
  void orderedToolsAndRecovery() {
    var frames =
        List.of(
            session(),
            frame("text", 2, "\"step\":1,\"text\":\"a\""),
            frame("text", 3, "\"step\":1,\"text\":\"b\""),
            frame("thinking", 4, "\"step\":1,\"text\":\"h\""),
            frame(
                "tool",
                5,
                "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"shell\",\"action\":{\"kind\":\"run_command\"},\"input\":\"[1]\""),
            frame("text", 6, "\"step\":1,\"text\":\"z\""),
            frame(
                "tool",
                7,
                "\"step\":1,\"callId\":\"c\",\"state\":\"ended\",\"tool\":\"shell\",\"action\":{\"kind\":\"run_command\",\"command\":\"ls\"},\"result\":\"ok\",\"exitCode\":0,\"output\":{\"text\":\"done\",\"images\":1,\"other\":0,\"truncated\":true,\"bytes\":50},\"fileChanges\":[{\"path\":\"a\",\"status\":\"modified\"}]"),
            frame(
                "step",
                8,
                "\"step\":1,\"continues\":true,\"usage\":{\"input\":0,\"output\":0,\"cacheRead\":0,\"cacheWrite\":0},\"model\":\"m\",\"effort\":\"high\",\"context\":{\"tokens\":0,\"window\":100},\"cost\":{\"amount\":\"0.01\",\"currency\":\"USD\"}"),
            frame("step", 9, "\"step\":2,\"continues\":false"));
    var a = LocalStepCheckpoint.initial();
    var b = a;
    var actions = new ArrayList<LocalStepAction>();
    for (var f : frames) {
      var x = new LocalStepProjector(EXECUTION, "pi").apply(a, f);
      var y = new LocalStepProjector(EXECUTION, "pi").apply(b, f);
      assertEquals(x, y);
      a = x.checkpoint();
      b = LocalStepCheckpoint.fromJson(y.checkpoint().toJson());
      assertEquals(a, b);
      actions.addAll(x.actions());
    }
    var close = (LocalStepAction.CloseStep) actions.get(1);
    assertEquals(
        List.of("ab", "h", "c", "z"),
        close.contents().stream()
            .map(
                c ->
                    c instanceof TextMessageContent t
                        ? t.text()
                        : c instanceof ThinkingMessageContent t
                            ? t.text()
                            : ((ToolCallMessageContent) c).toolCallId())
            .toList());
    assertEquals(
        "{\"input\":\"[1]\"}", ((ToolCallMessageContent) close.contents().get(2)).argumentsJson());
    assertEquals(1, close.results().size());
    assertFalse(close.results().getFirst().content().error());
    assertTrue(close.results().getFirst().content().detailsJson().contains("\"images\":1"));
    assertTrue(close.results().getFirst().content().detailsJson().contains("fileChanges"));
    assertNotNull(close.usage());
    assertEquals(0, close.usage().inputTokens());
    assertEquals("m", close.nativeStep().model());
    assertEquals(100, close.nativeStep().contextWindow());
    assertNull(((LocalStepAction.CloseStep) actions.getLast()).usage());
  }

  @Test
  void parametersAndUnknownResults() {
    for (String input : List.of("{}", "[]", "raw")) {
      var c = start();
      String escaped = input.replace("\"", "\\\"");
      var t =
          frame(
              "tool",
              2,
              "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"t\",\"input\":\""
                  + escaped
                  + "\",\"action\":{\"kind\":\"other\"}");
      c = new LocalStepProjector(EXECUTION, "pi").apply(c, t).checkpoint();
      var close =
          (LocalStepAction.CloseStep)
              new LocalStepProjector(EXECUTION, "pi")
                  .apply(c, frame("step", 3, "\"step\":1,\"continues\":false"))
                  .actions()
                  .getFirst();
      var call = (ToolCallMessageContent) close.contents().getFirst();
      assertEquals(
          input.equals("{}") ? "{}" : "{\"input\":\"" + input + "\"}", call.argumentsJson());
      assertEquals("native", call.rendererKey());
      assertTrue(close.results().getFirst().content().error());
      assertTrue(
          ((TextMessageContent) close.results().getFirst().content().contents().getFirst())
              .text()
              .contains("unknown"));
    }
  }

  @Test
  void emptyDuplicateAndErrors() {
    var c = start();
    assertEquals(c, new LocalStepProjector(EXECUTION, "pi").apply(c, session()).checkpoint());
    var empty =
        new LocalStepProjector(EXECUTION, "pi")
            .apply(c, frame("step", 2, "\"step\":1,\"continues\":false"));
    assertEquals(2, empty.actions().size());
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () ->
            new LocalStepProjector(EXECUTION, "pi")
                .apply(c, frame("text", 2, "\"step\":2,\"text\":\"x\"")));
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () ->
            new LocalStepProjector(EXECUTION, "pi")
                .apply(
                    LocalStepCheckpoint.initial(), frame("text", 1, "\"step\":1,\"text\":\"x\"")));
    assertThrows(
        UnsupportedOperationException.class,
        () -> new LocalStepProjector(EXECUTION, "pi").apply(c, frame("resumed", 3, "")));
    assertThrows(
        UnsupportedOperationException.class,
        () -> new LocalStepProjector(EXECUTION, "pi").apply(c, frame("resumed", 2, "")));
  }

  @Test
  void hundredThousandFragmentsShareAllPreviousNodes() {
    var c = start();
    long copied = 0;
    for (int i = 0; i < 100000; i++) {
      var old = c;
      c =
          new LocalStepProjector(EXECUTION, "pi")
              .apply(c, new LocalStepFrame.Text("e", i + 2, 1, "x"))
              .checkpoint();
      assertSame(
          old.openStep() == null ? null : old.openStep().contents(),
          c.openStep().contents().tail());
      copied++;
    }
    assertEquals(100000, copied);
    assertEquals(100000, c.openStep().contents().size());
    assertEquals(
        100000,
        ((TextMessageContent) LocalStepProjector.contents(c.openStep()).getFirst())
            .text()
            .length());
    assertEquals(c, LocalStepCheckpoint.fromJson(c.toJson()));
  }

  @Test
  void reservedActionsAndOpeningCheckpointRoundTrip() {
    var openings =
        List.<LocalStepAction.Opening>of(
            new LocalStepAction.Opening.InitialInput(),
            new LocalStepAction.Opening.Continuation(),
            new LocalStepAction.Opening.JobWakeup(),
            new LocalStepAction.Opening.SteerInputs(List.of("a", "b")));
    var c =
        new LocalStepCheckpoint(
            null, 0, false, 0, openings, null, List.of(), List.of(), null, false);
    assertEquals(c, LocalStepCheckpoint.fromJson(c.toJson()));
    assertEquals(c.hashCode(), LocalStepCheckpoint.fromJson(c.toJson()).hashCode());
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () -> LocalStepCheckpoint.fromJson(c.toJson().replace("JobWakeup", "bad")));
    var outcome = new LocalStepFrame.Outcome("completed", null, null);
    assertEquals(outcome, new LocalStepAction.Finish(outcome).outcome());
    assertEquals(1, new LocalStepAction.EnterWaiting(1).jobs());
    assertNotNull(new LocalStepAction.Resume());
    assertNotNull(new LocalStepAction.WriteGapNotice());
    assertNull(new LocalStepAction.WriteReceipt(null).receipt());
    var compact = new LocalStepFrame.Compaction("e", 1, "native", null, null, null);
    assertEquals(compact, new LocalStepAction.WriteCompaction(compact).frame());
    var parts = LocalStepCheckpoint.Parts.append(null, new LocalStepCheckpoint.Part("text", "a"));
    assertEquals(parts.hashCode(), LocalStepCheckpoint.Parts.of(parts.ordered()).hashCode());
    assertNotEquals(parts, "a");
  }

  @Test
  void preservesRuntimeInvocationMetricsAndMissingInput() {
    var projector = new LocalStepProjector(EXECUTION, "claude");
    var c = projector.apply(LocalStepCheckpoint.initial(), session()).checkpoint();
    c =
        projector
            .apply(
                c,
                frame(
                    "tool",
                    2,
                    "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"t\",\"action\":{\"kind\":\"other\"},\"inputTruncated\":true"))
            .checkpoint();
    var close =
        (LocalStepAction.CloseStep)
            projector
                .apply(
                    c,
                    frame(
                        "step",
                        3,
                        "\"step\":1,\"continues\":false,\"decodeMillis\":12,\"truncated\":true"))
                .actions()
                .getFirst();
    assertEquals("claude", close.nativeStep().runtime());
    assertEquals(12L, close.decodeMillis());
    assertTrue(close.truncated());
    assertEquals("{}", ((ToolCallMessageContent) close.contents().getFirst()).argumentsJson());
    assertEquals(
        LocalStepProtocol.invocationId(EXECUTION, "c"), close.results().getFirst().invocationId());
    assertEquals(ToolResultStatus.UNKNOWN, close.results().getFirst().status());
    assertTrue(close.results().getFirst().content().detailsJson().contains("\"truncated\":true"));
  }
}
