package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.TestIds.id;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.*;

class LocalStepLifecycleTest {
  private static final LocalStepProjector PROJECTOR = new LocalStepProjector("pi");

  private static LocalStepFrame f(String type, String fields) {
    return LocalStepProjectorTest.frame(type, 1, fields);
  }

  private static LocalStepFrame text(int n) {
    return f("text", "\"step\":" + n + ",\"text\":\"hello\"");
  }

  private static LocalStepFrame step(int n, boolean more) {
    return f("step", "\"step\":" + n + ",\"continues\":" + more);
  }

  private static LocalStepFrame end(String kind) {
    return f(
        "ended", "\"outcome\":{\"kind\":\"" + kind + "\",\"code\":\"E\",\"message\":\"error\"}");
  }

  private static LocalStepFrame job(String id, String status) {
    return f(
        "job",
        "\"job\":{\"jobId\":\""
            + id
            + "\",\"kind\":\"SHELL\",\"status\":\""
            + status
            + "\",\"title\":\"title\",\"callId\":\"call\",\"model\":\"model\",\"activity\":\"work\",\"turns\":2,\"toolCalls\":3,\"startedAt\":\"2026-01-01T00:00:00.123456Z\",\"stoppable\":true,\"report\":\"report\",\"error\":\"error\"}");
  }

  private static LocalStepFrame input(String id) {
    return f("input", "\"requestId\":\"" + id + "\"");
  }

  private static LocalStepFrame waiting(int count) {
    return f("waiting", "\"jobs\":" + count);
  }

  private static LocalStepFrame resumed() {
    return f("resumed", "");
  }

  private static LocalStepFrame tool() {
    return f(
        "tool",
        "\"step\":1,\"callId\":\"call\",\"tool\":\"bash\",\"state\":\"started\",\"action\":{\"kind\":\"run_command\"}");
  }

  /** Resequence handmade facts, comparing every action and checkpoint across a JSON restart. */
  private static LocalStepProjector.Projection run(LocalStepFrame... body) {
    var frames = new ArrayList<LocalStepFrame>();
    frames.add(LocalStepProjectorTest.session());
    frames.addAll(List.of(body));
    var direct = LocalStepCheckpoint.initial();
    var restored = direct;
    var actions = new ArrayList<LocalStepAction>();
    int seq = 0;
    for (var raw : frames) {
      var tree = HarnessJson.STRICT_DECIMAL.valueToTree(raw);
      var object = (ObjectNode) tree;
      String type = raw.getClass().getSimpleName().toLowerCase(Locale.ROOT);
      object.put("type", type);
      object.put("seq", ++seq);
      if (raw instanceof LocalStepFrame.Question question) {
        object.remove("questionJson");
        object.set("question", HarnessJson.STRICT_DECIMAL.readTree(question.questionJson()));
      }
      stripNulls(object);
      var frame = LocalStepProtocol.decode(object.toString());
      LocalStepProjector.Projection a, b;
      try {
        a = PROJECTOR.apply(direct, frame);
      } catch (LocalStepProtocol.ProtocolException error) {
        var checkpoint = restored;
        assertThrows(
            LocalStepProtocol.ProtocolException.class, () -> PROJECTOR.apply(checkpoint, frame));
        throw error;
      }
      b = PROJECTOR.apply(restored, frame);
      assertEquals(a, b);
      direct = a.checkpoint();
      var reloaded = b.checkpoint();
      restored =
          LocalStepCheckpoint.fromJson(
              reloaded.toJson(),
              reloaded.ended(),
              reloaded.nativeSession() == null ? null : reloaded.nativeSession().nativeSessionId());
      assertEquals(direct, restored);
      actions.addAll(a.actions());
    }
    return new LocalStepProjector.Projection(direct, actions);
  }

  private static void stripNulls(JsonNode node) {
    if (node instanceof ObjectNode object) {
      for (String key : new ArrayList<>(object.propertyNames())) {
        if (object.get(key).isNull()) {
          object.remove(key);
        } else {
          stripNulls(object.get(key));
        }
      }
    } else if (node.isArray()) {
      for (JsonNode child : node) {
        stripNulls(child);
      }
    }
  }

  private static List<LocalStepAction.OpenStep> opens(LocalStepProjector.Projection p) {
    return p.actions().stream()
        .filter(LocalStepAction.OpenStep.class::isInstance)
        .map(LocalStepAction.OpenStep.class::cast)
        .toList();
  }

  private static List<LocalStepAction.CloseStep> closes(LocalStepProjector.Projection p) {
    return p.actions().stream()
        .filter(LocalStepAction.CloseStep.class::isInstance)
        .map(LocalStepAction.CloseStep.class::cast)
        .toList();
  }

  private static List<LocalStepAction.WriteReceipt> receipts(LocalStepProjector.Projection p) {
    return p.actions().stream()
        .filter(LocalStepAction.WriteReceipt.class::isInstance)
        .map(LocalStepAction.WriteReceipt.class::cast)
        .toList();
  }

  @Test
  void completionContinuationAndEmpty() {
    var pending = run(text(1), step(1, false));
    assertNotNull(pending.checkpoint().pendingClose());
    assertTrue(closes(pending).isEmpty());
    assertNotNull(pending.checkpoint().openStep());
    var single = run(text(1), step(1, false), end("completed"));
    assertEquals(1, closes(single).size());
    assertTrue(single.checkpoint().ended());
    var multi = run(text(1), step(1, true), text(2), step(2, false), end("completed"));
    assertEquals(2, closes(multi).size());
    assertInstanceOf(LocalStepAction.Opening.Continuation.class, opens(multi).get(1).opening());
    var empty = run(step(1, false), end("completed"));
    assertEquals(List.of(new TextMessageContent("")), closes(empty).getFirst().contents());
  }

  @Test
  void waitingWakeupAndJobMapping() {
    var live = run(job("j", "RUNNING"), job("j", "STOPPING"));
    assertEquals(1, live.checkpoint().liveJobs().size());
    assertEquals("STOPPING", live.checkpoint().liveJobs().getFirst().status().name());
    assertEquals(
        List.of("a", "b"),
        run(job("b", "RUNNING"), job("a", "RUNNING")).checkpoint().liveJobs().stream()
            .map(j -> j.jobId())
            .toList());
    var view = live.checkpoint().liveJobs().getFirst();
    assertEquals(123, view.startedAt().toEpochMilli() % 1000);
    assertEquals("call", view.toolCallId());
    assertEquals(2, view.turns());
    assertEquals(3, view.toolCalls());
    assertEquals("model", view.model());
    assertEquals("work", view.activity());
    assertTrue(view.stoppable());
    assertNull(view.deadlineAt());
    var p =
        run(
            tool(),
            job("j", "RUNNING"),
            step(1, false),
            waiting(1),
            job("j", "COMPLETED"),
            resumed(),
            text(2),
            step(2, false),
            end("completed"));
    assertInstanceOf(LocalStepAction.Opening.JobWakeup.class, opens(p).get(1).opening());
    assertEquals(1, receipts(p).size());
    assertEquals("report", receipts(p).getFirst().receipt().report());
    assertEquals("error", receipts(p).getFirst().receipt().error());
    assertFalse(p.checkpoint().waiting());
  }

  @Test
  void receiptsAfterCloseForActiveAndPendingSteps() {
    for (boolean pending : List.of(false, true)) {
      var p =
          pending
              ? run(
                  text(1),
                  step(1, false),
                  job("j", "COMPLETED"),
                  resumed(),
                  text(2),
                  step(2, false),
                  end("completed"))
              : run(
                  text(1),
                  job("j", "COMPLETED"),
                  step(1, true),
                  text(2),
                  step(2, false),
                  end("completed"));
      assertTrue(
          p.actions().indexOf(closes(p).getFirst()) < p.actions().indexOf(receipts(p).getFirst()));
      assertInstanceOf(LocalStepAction.Opening.JobWakeup.class, opens(p).get(1).opening());
    }
  }

  @Test
  void multipleJobsAndReruns() {
    var p =
        run(
            text(1),
            job("a", "RUNNING"),
            job("b", "STOPPING"),
            job("a", "COMPLETED"),
            job("b", "FAILED"),
            step(1, true),
            text(2),
            step(2, false),
            end("completed"));
    assertEquals(List.of("a", "b"), receipts(p).stream().map(r -> r.receipt().jobId()).toList());
    assertEquals(1, p.actions().indexOf(closes(p).getFirst()));
    var rerun =
        run(job("a", "COMPLETED"), job("a", "RUNNING"), job("a", "CANCELLED"), end("completed"));
    assertEquals(2, receipts(rerun).size());
    assertTrue(rerun.checkpoint().liveJobs().isEmpty());
  }

  @Test
  void steerPriorityAndOrderedInputs() {
    var p =
        run(
            text(1),
            step(1, false),
            waiting(0),
            input("a"),
            input("b"),
            job("j", "COMPLETED"),
            resumed(),
            text(2),
            step(2, false),
            end("completed"));
    assertEquals(
        new LocalStepAction.Opening.SteerInputs(List.of("a", "b")), opens(p).get(1).opening());
    assertTrue(p.checkpoint().pendingInputs().isEmpty());
  }

  @Test
  void resumedWithoutReceiptContinues() {
    var p =
        run(
            text(1),
            step(1, false),
            waiting(0),
            resumed(),
            text(2),
            step(2, false),
            end("completed"));
    assertInstanceOf(LocalStepAction.Opening.Continuation.class, opens(p).get(1).opening());
  }

  @Test
  void stopTextToolAndWaiting() {
    assertEquals(1, run(end("aborted")).actions().size());
    for (var content : List.of(text(1), tool())) {
      var p = run(content, step(1, false), end("aborted"));
      assertEquals(LocalStepAction.StepOutcome.STOPPED, closes(p).getFirst().outcome());
      if (content instanceof LocalStepFrame.Tool) {
        assertEquals(
            ToolResultStatus.CANCELLED, closes(p).getFirst().results().getFirst().status());
      }
    }
    var p = run(job("j", "RUNNING"), waiting(1), job("j", "CANCELLED"), end("aborted"));
    assertTrue(closes(p).isEmpty());
    assertEquals(1, receipts(p).size());
    assertInstanceOf(LocalStepAction.Finish.class, p.actions().getLast());
  }

  @Test
  void failuresHandledCompactionAndQuestion() {
    var noModel = run(end("failed"));
    assertTrue(opens(noModel).isEmpty());
    assertTrue(closes(noModel).isEmpty());
    var noModelFinish = (LocalStepAction.Finish) noModel.actions().getLast();
    assertEquals("failed", noModelFinish.outcome().kind());
    assertEquals("E", noModelFinish.outcome().code());
    assertEquals("error", noModelFinish.outcome().message());

    var afterStep = run(text(1), step(1, false), end("failed"));
    var error = closes(afterStep).getLast();
    assertEquals(LocalStepAction.StepOutcome.FAILED, error.outcome());
    assertEquals("E", error.errorCode());
    assertEquals("error", error.errorMessage());
    assertTrue(error.contents().isEmpty());
    var codes = new LinkedHashMap<String, String>();
    codes.put(null, "LOCAL_TURN_FAILED");
    codes.put(" ", "LOCAL_TURN_FAILED");
    codes.put("operation-failed", "OPERATION_FAILED");
    codes.put("1", "LOCAL_1");
    codes.put("c".repeat(70), "C".repeat(64));
    codes.forEach(
        (code, expected) -> {
          var outcome = new LocalStepFrame.Outcome("failed", code, " ");
          var finish =
              (LocalStepAction.Finish)
                  run(new LocalStepFrame.Ended("e", 1, outcome)).actions().getLast();
          assertEquals(expected, finish.outcome().code());
          assertEquals("Local execution failed.", finish.outcome().message());
        });
    var handled = run(end("handled"));
    var handledFinish = (LocalStepAction.Finish) handled.actions().getLast();
    assertEquals("LOCAL_INPUT_HANDLED", handledFinish.outcome().code());
    assertTrue(handledFinish.outcome().message().contains("handled"));
    var compact = run(f("compaction", "\"trigger\":\"manual\""), end("completed"));
    assertTrue(opens(compact).isEmpty());
    assertInstanceOf(LocalStepAction.WriteCompaction.class, compact.actions().getFirst());
    var question = new LocalStepFrame.Question("e", 1, "q", LocalStepGapViewTest.QUESTION_JSON);
    var c = run(question).checkpoint();
    assertEquals("q", c.question().requestId());
    assertNull(run(question, text(1)).checkpoint().question());
    assertNull(run(question, step(1, false)).checkpoint().question());
    assertNull(run(question, end("completed")).checkpoint().question());
    assertTrue(run(question).actions().isEmpty());
  }

  @Test
  void checkpointShapeIsNestedObjectWithoutEndedOrTopLevelWaiting() {
    var ended = run(text(1), step(1, false), end("completed")).checkpoint();
    var node = ended.toJson();
    assertFalse(node.has("ended"));
    var journal = HarnessJson.STRICT_DECIMAL.createObjectNode();
    ended.writeTo(journal);
    assertTrue(journal.get("checkpoint").isObject());
    assertFalse(journal.has("waiting"));
    assertFalse(journal.has("ended"));
    assertFalse(journal.get("checkpoint").has("ended"));
    assertEquals(node, journal.get("checkpoint"));
    assertTrue(LocalStepCheckpoint.fromJournal(journal, true, "s").ended());
    assertFalse(LocalStepCheckpoint.fromJournal(journal, false, "s").ended());
    assertFalse(node.path("nativeSession").has("nativeSessionId"));
    assertEquals(
        "s",
        LocalStepCheckpoint.fromJournal(journal, false, "s").nativeSession().nativeSessionId());
    assertThrows(
        IllegalArgumentException.class,
        () -> LocalStepCheckpoint.fromJournal(journal, false, null));
    assertTrue(
        LocalStepCheckpoint.fromJournal(HarnessJson.STRICT_DECIMAL.createObjectNode(), false, null)
            .equals(LocalStepCheckpoint.initial()));
    for (String invalid : List.of("null", "\"text\"", "[]")) {
      var bad = HarnessJson.STRICT_DECIMAL.readTree("{\"checkpoint\":" + invalid + "}");
      assertThrows(
          IllegalArgumentException.class,
          () -> LocalStepCheckpoint.fromJournal(bad, false, null),
          invalid);
    }
    var finished = ended.toJson().deepCopy();
    ((ObjectNode) finished).remove("lastSeq");
    assertThrows(
        IllegalArgumentException.class, () -> LocalStepCheckpoint.fromJson(finished, false, "s"));
  }

  @Test
  void invalidBoundariesAndCounts() {
    for (var body :
        List.of(
            List.of(text(1), end("completed")),
            List.of(text(1), input("a")),
            List.of(text(1), waiting(0)),
            List.of(text(1), step(1, true), waiting(0)))) {
      assertThrows(
          LocalStepProtocol.ProtocolException.class,
          () -> run(body.toArray(LocalStepFrame[]::new)));
    }
  }

  @Test
  void waitingAndResumeUpdateCheckpointWithoutHistoryActions() {
    var waiting = run(waiting(0));
    assertTrue(waiting.checkpoint().waiting());
    assertTrue(waiting.actions().isEmpty());

    var resumed = run(waiting(0), resumed());
    assertFalse(resumed.checkpoint().waiting());
    assertTrue(resumed.actions().isEmpty());
  }

  @Test
  void redundantCountsAndUnknownReceiptsAtEnd() {
    var p = run(job("b", "RUNNING"), job("a", "RUNNING"), waiting(99), end("completed"));
    assertEquals(List.of("a", "b"), receipts(p).stream().map(r -> r.receipt().jobId()).toList());
    assertTrue(receipts(p).stream().allMatch(r -> r.receipt().status().name().equals("UNKNOWN")));
    assertTrue(p.checkpoint().liveJobs().isEmpty());
  }
}
