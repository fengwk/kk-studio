package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.NotificationText;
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

  @Test
  void settlesDeliveredInputsWithoutReplayingThemAndPreservesUncertainDelivery() {
    var projector = new LocalStepProjector(EXECUTION, "pi");
    for (String receipt : List.of("DELIVERED", "DELIVERY_UNKNOWN")) {
      var checkpoint = projector.includePendingInputs(start(), Map.of("steer:1", receipt));
      checkpoint =
          LocalStepCheckpoint.fromJson(
              checkpoint.toJson(),
              false,
              checkpoint.nativeSession() == null
                  ? null
                  : checkpoint.nativeSession().nativeSessionId());
      var failed =
          projector.terminate(checkpoint, new LocalStepFrame.Outcome("completed", null, null));
      var open = (LocalStepAction.OpenStep) failed.actions().getFirst();
      assertEquals(
          List.of("steer:1"), ((LocalStepAction.Opening.SteerInputs) open.opening()).requestIds());
      var close = (LocalStepAction.CloseStep) failed.actions().get(1);
      assertEquals(
          receipt.equals("DELIVERED") ? "LOCAL_INPUT_UNANSWERED" : "LOCAL_INPUT_UNCERTAIN",
          close.errorCode());
      assertTrue(failed.checkpoint().ended());
      assertTrue(
          projector
              .terminate(failed.checkpoint(), new LocalStepFrame.Outcome("completed", null, null))
              .actions()
              .isEmpty());
      var stopped =
          projector.terminate(checkpoint, new LocalStepFrame.Outcome("aborted", null, null));
      assertEquals(
          LocalStepAction.StepOutcome.STOPPED,
          ((LocalStepAction.CloseStep) stopped.actions().get(1)).outcome());
    }
  }

  static LocalStepCheckpoint start() {
    return new LocalStepProjector(EXECUTION, "pi")
        .apply(LocalStepCheckpoint.initial(), session())
        .checkpoint();
  }

  /** 本地运行时可能为成功任务上报空串 error，回执与模型文本都不能因此出现错误块。 */
  @Test
  void completedJobWithEmptyErrorHasNoErrorDetail() {
    var actions =
        new LocalStepProjector(EXECUTION, "pi")
            .apply(
                start(),
                frame(
                    "job",
                    2,
                    "\"job\":{\"jobId\":\"j\",\"kind\":\"SHELL\",\"status\":\"COMPLETED\",\"title\":\"t\",\"report\":\"done\",\"error\":\"\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":false}"))
            .actions();
    var receipt = ((LocalStepAction.WriteReceipt) actions.getFirst()).receipt();
    assertNull(receipt.error());
    assertFalse(NotificationText.render(receipt).contains("<error>"));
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
                "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"bash\",\"action\":{\"kind\":\"run_command\"},\"input\":\"[1]\""),
            frame("text", 6, "\"step\":1,\"text\":\"z\""),
            frame(
                "tool",
                7,
                "\"step\":1,\"callId\":\"c\",\"state\":\"ended\",\"tool\":\"bash\",\"action\":{\"kind\":\"run_command\"},\"result\":\"ok\",\"exitCode\":0,\"output\":{\"text\":\"done\",\"images\":1,\"other\":0,\"truncated\":true,\"bytes\":50},\"fileChanges\":[{\"path\":\"a\",\"status\":\"modified\"}]"),
            frame(
                "step",
                8,
                "\"step\":1,\"continues\":true,\"usage\":{\"input\":0,\"output\":0,\"cacheRead\":0,\"cacheWrite\":0},\"model\":\"m\",\"effort\":\"high\",\"context\":{\"tokens\":0,\"window\":100},\"cost\":{\"amount\":\"0.01\",\"currency\":\"USD\"}"),
            frame("step", 9, "\"step\":2,\"continues\":true"));
    var a = LocalStepCheckpoint.initial();
    var b = a;
    var actions = new ArrayList<LocalStepAction>();
    for (var f : frames) {
      var x = new LocalStepProjector(EXECUTION, "pi").apply(a, f);
      var y = new LocalStepProjector(EXECUTION, "pi").apply(b, f);
      assertEquals(x, y);
      a = x.checkpoint();
      var reloaded = y.checkpoint();
      b =
          LocalStepCheckpoint.fromJson(
              reloaded.toJson(),
              false,
              reloaded.nativeSession() == null ? null : reloaded.nativeSession().nativeSessionId());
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
                  .apply(c, frame("step", 3, "\"step\":1,\"continues\":true"))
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

  /** 超范围数字与普通文本原生输入一样回退为 input 包装。 */
  @Test
  void outOfRangeNumericInputFallsBackLikePlainText() {
    for (String input : new String[] {"raw", "1e99999999999", "-1e-99999999999"}) {
      var c = start();
      var t =
          frame(
              "tool",
              2,
              "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"t\",\"input\":\""
                  + input
                  + "\",\"action\":{\"kind\":\"other\"}");
      c = new LocalStepProjector(EXECUTION, "pi").apply(c, t).checkpoint();
      var close =
          (LocalStepAction.CloseStep)
              new LocalStepProjector(EXECUTION, "pi")
                  .apply(c, frame("step", 3, "\"step\":1,\"continues\":true"))
                  .actions()
                  .getFirst();
      var call = (ToolCallMessageContent) close.contents().getFirst();
      assertEquals("{\"input\":\"" + input + "\"}", call.argumentsJson());
    }
  }

  @Test
  void emptyDuplicateAndErrors() {
    var c = start();
    assertEquals(c, new LocalStepProjector(EXECUTION, "pi").apply(c, session()).checkpoint());
    var empty =
        new LocalStepProjector(EXECUTION, "pi")
            .apply(c, frame("step", 2, "\"step\":1,\"continues\":true"));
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
    assertTrue(
        new LocalStepProjector(EXECUTION, "pi")
            .apply(c, frame("resumed", 3, ""))
            .checkpoint()
            .gapSeen());
    assertDoesNotThrow(
        () -> new LocalStepProjector(EXECUTION, "pi").apply(c, frame("resumed", 2, "")));
  }

  @Test
  void aRunThatNeverOpenedASessionKeepsItsOwnFailure() {
    var projection =
        new LocalStepProjector(EXECUTION, "claude")
            .apply(
                LocalStepCheckpoint.initial(),
                frame(
                    "ended",
                    1,
                    "\"outcome\":{\"kind\":\"failed\",\"code\":\"session_open_failed\",\"message\":\"not signed in\"}"));
    assertTrue(projection.checkpoint().ended());
    var failed =
        projection.actions().stream()
            .filter(LocalStepAction.CloseStep.class::isInstance)
            .map(LocalStepAction.CloseStep.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals("SESSION_OPEN_FAILED", failed.errorCode());
    assertEquals("not signed in", failed.errorMessage());
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () ->
            new LocalStepProjector(EXECUTION, "claude")
                .apply(
                    LocalStepCheckpoint.initial(),
                    frame("ended", 1, "\"outcome\":{\"kind\":\"completed\"}")));
  }

  // Daemon 无法启动桥接进程时发出的结束帧能通过协议解码，启动失败的原因就是本轮错误码。
  @Test
  void aBridgeThatCouldNotLaunchKeepsItsOwnFailure() {
    var ended =
        LocalStepProtocol.decode(
            "{\"type\":\"ended\",\"streamEpoch\":\"e\",\"seq\":1,\"outcome\":{\"kind\":\"failed\","
                + "\"code\":\"launch_failed\",\"message\":\"could not launch the local bridge\"}}");
    var failed =
        new LocalStepProjector(EXECUTION, "claude")
            .apply(LocalStepCheckpoint.initial(), ended).actions().stream()
                .filter(LocalStepAction.CloseStep.class::isInstance)
                .map(LocalStepAction.CloseStep.class::cast)
                .findFirst()
                .orElseThrow();
    assertEquals("LAUNCH_FAILED", failed.errorCode());
    assertEquals("could not launch the local bridge", failed.errorMessage());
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
    assertEquals(
        c,
        LocalStepCheckpoint.fromJson(
            c.toJson(),
            false,
            c.nativeSession() == null ? null : c.nativeSession().nativeSessionId()));
  }

  @Test
  void reservedActionsAndOpeningCheckpointRoundTrip() {
    var c = LocalStepCheckpoint.initial();
    assertEquals(
        c,
        LocalStepCheckpoint.fromJson(
            c.toJson(),
            false,
            c.nativeSession() == null ? null : c.nativeSession().nativeSessionId()));
    assertEquals(
        c.hashCode(),
        LocalStepCheckpoint.fromJson(
                c.toJson(),
                false,
                c.nativeSession() == null ? null : c.nativeSession().nativeSessionId())
            .hashCode());
    var outcome = new LocalStepFrame.Outcome("completed", null, null);
    assertEquals(outcome, new LocalStepAction.Finish(outcome).outcome());
    assertNotNull(new LocalStepAction.EnterWaiting());
    assertNotNull(new LocalStepAction.Resume());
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
                    "\"step\":1,\"callId\":\"c\",\"state\":\"started\",\"tool\":\"t\",\"action\":{\"kind\":\"other\"},\"input\":\"{}\",\"inputTruncated\":true"))
            .checkpoint();
    var close =
        (LocalStepAction.CloseStep)
            projector
                .apply(
                    c,
                    frame(
                        "step",
                        3,
                        "\"step\":1,\"continues\":true,\"decodeMillis\":12,\"truncated\":true"))
                .actions()
                .getFirst();
    assertEquals("claude", close.nativeStep().runtime());
    assertEquals(12L, close.decodeMillis());
    assertTrue(close.nativeStep().truncated());
    assertEquals("{}", ((ToolCallMessageContent) close.contents().getFirst()).argumentsJson());
    assertEquals(
        LocalStepProtocol.invocationId(EXECUTION, "c"), close.results().getFirst().invocationId());
    assertEquals(ToolResultStatus.UNKNOWN, close.results().getFirst().status());
    assertTrue(close.results().getFirst().content().detailsJson().contains("\"truncated\":true"));
  }
}
