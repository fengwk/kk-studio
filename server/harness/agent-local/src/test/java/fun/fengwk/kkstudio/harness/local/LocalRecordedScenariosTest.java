package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Stream;

class LocalRecordedScenariosTest {
  static Stream<JsonNode> scenarios() throws Exception {
    try (var input =
        LocalRecordedScenariosTest.class.getResourceAsStream("/bridge-scenarios/scenarios.json")) {
      var result = new ArrayList<JsonNode>();
      HarnessJson.STRICT_DECIMAL.readTree(input).path("scenarios").forEach(result::add);
      return result.stream();
    }
  }

  static JsonNode scenario(String name) throws Exception {
    try (var input =
        LocalRecordedScenariosTest.class.getResourceAsStream("/bridge-scenarios/scenarios.json")) {
      for (var scenario : HarnessJson.STRICT_DECIMAL.readTree(input).path("scenarios")) {
        if (scenario.path("name").asString().equals(name)) {
          return scenario;
        }
      }
      throw new AssertionError("missing bridge scenario: " + name);
    }
  }

  static List<LocalStepFrame> frames(JsonNode scenario) {
    var result = new ArrayList<LocalStepFrame>();
    for (var packed : scenario.path("frames")) {
      var frame = (ObjectNode) packed.deepCopy();
      if (frame.has("textRepeat")) {
        var repeat = frame.remove("textRepeat");
        frame.put("text", repeat.path("value").asString().repeat(repeat.path("count").asInt()));
      }
      result.add(LocalStepProtocol.decode(frame.toString()));
    }
    return result;
  }

  static LocalStepProjector.Projection project(String runtime, List<LocalStepFrame> frames) {
    var projector = new LocalStepProjector(new UUID(0, 1), runtime);
    var a = LocalStepCheckpoint.initial();
    var b = a;
    var actions = new ArrayList<LocalStepAction>();
    for (var frame : frames) {
      var x = projector.apply(a, frame);
      var y = projector.apply(b, frame);
      assertEquals(x, y);
      a = x.checkpoint();
      var reloaded = y.checkpoint();
      b =
          LocalStepCheckpoint.fromJson(
              reloaded.toJson(),
              reloaded.ended(),
              reloaded.nativeSession() == null ? null : reloaded.nativeSession().nativeSessionId());
      assertEquals(a, b);
      assertEquals(LocalStepView.from(a), LocalStepView.from(b));
      actions.addAll(x.actions());
    }
    return new LocalStepProjector.Projection(a, actions);
  }

  @ParameterizedTest(name = "{index}: {0}")
  @MethodSource("scenarios")
  void replayAndValidateRealBridgeOutput(JsonNode scenario) {
    var frames = frames(scenario);
    var p = project(scenario.path("runtime").asString(), frames);
    assertTrue(p.checkpoint().ended());
    new LocalActionEntryPath().convert(p.actions());
    var closes =
        p.actions().stream()
            .filter(LocalStepAction.CloseStep.class::isInstance)
            .map(LocalStepAction.CloseStep.class::cast)
            .toList();
    long expectedSteps = frames.stream().filter(LocalStepFrame.Step.class::isInstance).count();
    var ended = (LocalStepFrame.Ended) frames.getLast();
    assertEquals(expectedSteps + (ended.outcome().kind().equals("failed") ? 1 : 0), closes.size());
    var receipts =
        p.actions().stream()
            .filter(LocalStepAction.WriteReceipt.class::isInstance)
            .map(LocalStepAction.WriteReceipt.class::cast)
            .toList();
    var terminalJobs =
        frames.stream()
            .filter(LocalStepFrame.Job.class::isInstance)
            .map(LocalStepFrame.Job.class::cast)
            .filter(j -> !Set.of("RUNNING", "STOPPING").contains(j.job().status()))
            .toList();
    assertEquals(
        terminalJobs.stream().map(j -> j.job().status()).toList(),
        receipts.stream().map(r -> r.receipt().status().name()).toList());
    for (var close : closes) {
      if (close.outcome() == LocalStepAction.StepOutcome.FAILED) {
        continue;
      }
      var step =
          frames.stream()
              .filter(LocalStepFrame.Step.class::isInstance)
              .map(LocalStepFrame.Step.class::cast)
              .filter(s -> s.step() == close.step())
              .findFirst()
              .orElseThrow();
      assertEquals(step.model(), close.model());
      var tools = new LinkedHashMap<String, LocalStepFrame.Tool>();
      frames.stream()
          .filter(LocalStepFrame.Tool.class::isInstance)
          .map(LocalStepFrame.Tool.class::cast)
          .filter(t -> t.step() == close.step())
          .forEach(t -> tools.put(t.callId(), t));
      assertEquals(
          tools.values().stream().map(LocalStepFrame.Tool::tool).toList(),
          close.results().stream().map(t -> t.content().toolName()).toList());
      for (var result : close.results()) {
        var frame = tools.get(result.content().toolCallId());
        assertNotNull(frame);
        var expected =
            !frame.state().equals("ended")
                ? ToolResultStatus.UNKNOWN
                : switch (frame.result() == null ? "" : frame.result()) {
                  case "ok" -> ToolResultStatus.SUCCEEDED;
                  case "failed" -> ToolResultStatus.FAILED;
                  case "cancelled" -> ToolResultStatus.CANCELLED;
                  default -> ToolResultStatus.UNKNOWN;
                };
        assertEquals(expected, result.status());
      }
    }
    String expected =
        frames.stream()
            .filter(LocalStepFrame.Text.class::isInstance)
            .map(LocalStepFrame.Text.class::cast)
            .reduce("", (s, t) -> s + t.text(), (a, b) -> b);
    String actual =
        closes.stream()
            .flatMap(c -> c.contents().stream())
            .filter(TextMessageContent.class::isInstance)
            .map(TextMessageContent.class::cast)
            .reduce("", (s, t) -> s + t.text(), (a, b) -> b);
    assertEquals(expected, actual);
    assertEquals(ended.outcome(), ((LocalStepAction.Finish) p.actions().getLast()).outcome());
  }

  @Test
  void contractScenarioDecodesAndProjectsOptionalFieldsAndBoundaries() throws Exception {
    var scenario = scenario("contract: bridge frames cover OAR optional fields and boundaries");
    var frames = frames(scenario);
    var projection = project(scenario.path("runtime").asString(), frames);

    var question =
        frames.stream()
            .filter(LocalStepFrame.Question.class::isInstance)
            .map(LocalStepFrame.Question.class::cast)
            .findFirst()
            .orElseThrow();
    assertFalse(question.questionJson().contains("\0"));
    var questionJson = HarnessJson.STRICT_DECIMAL.readTree(question.questionJson());
    assertEquals(
        "Continue\uFFFD?", questionJson.path("questions").get(0).path("question").asString());
    assertEquals("Head\uFFFD", questionJson.path("questions").get(0).path("header").asString());
    assertEquals(
        "Yes\uFFFD",
        questionJson.path("questions").get(0).path("options").get(0).path("label").asString());
    var projector = new LocalStepProjector(new UUID(0, 1), "codex");
    var checkpoint = LocalStepCheckpoint.initial();
    for (var frame : frames) {
      checkpoint = projector.apply(checkpoint, frame).checkpoint();
      if (frame instanceof LocalStepFrame.Question) {
        assertNotNull(checkpoint.question());
        assertEquals(question.questionJson(), checkpoint.question().questionJson());
        break;
      }
    }

    var text =
        frames.stream()
            .filter(LocalStepFrame.Text.class::isInstance)
            .map(LocalStepFrame.Text.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals("a".repeat(16380) + "\uFFFD".repeat(4), text.text());
    assertEquals(16392, text.text().getBytes(StandardCharsets.UTF_8).length);
    assertFalse(text.text().contains("\0"));
    assertEquals(
        "think",
        frames.stream()
            .filter(LocalStepFrame.Thinking.class::isInstance)
            .map(LocalStepFrame.Thinking.class::cast)
            .findFirst()
            .orElseThrow()
            .text());

    var tools =
        frames.stream()
            .filter(LocalStepFrame.Tool.class::isInstance)
            .map(LocalStepFrame.Tool.class::cast)
            .toList();
    var longTool =
        tools.stream()
            .filter(t -> t.state().equals("ended") && t.callId().startsWith("sha256:"))
            .findFirst()
            .orElseThrow();
    assertTrue(longTool.callId().matches("sha256:[0-9a-f]{64}"));
    assertEquals("b".repeat(32764) + "\uFFFD".repeat(4), longTool.input());
    assertEquals("c".repeat(16380) + "\uFFFD".repeat(4), longTool.output().text());
    assertEquals(16384, longTool.output().bytes());
    assertEquals(1, longTool.output().images());
    assertEquals(1, longTool.output().other());
    assertFalse(longTool.output().truncated());
    assertEquals(-1073741819, longTool.exitCode());
    assertEquals("edit_file", longTool.action().kind());
    assertEquals(32, longTool.fileChanges().size());
    assertEquals(
        List.of(
            new LocalStepFrame.FileChange("added.txt", "added"),
            new LocalStepFrame.FileChange("before.txt", "modified"),
            new LocalStepFrame.FileChange("deleted.txt", "deleted"),
            new LocalStepFrame.FileChange("unknown.txt", "unknown")),
        longTool.fileChanges().subList(0, 4));
    var failedTool =
        tools.stream()
            .filter(t -> t.callId().equals("call-fail") && t.state().equals("ended"))
            .findFirst()
            .orElseThrow();
    assertEquals("failed", failedTool.result());
    assertEquals(1, failedTool.exitCode());
    assertEquals("run_command", failedTool.action().kind());
    assertEquals("false", failedTool.action().command());
    var deltaTool =
        tools.stream()
            .filter(t -> t.callId().equals("call-delta") && t.state().equals("ended"))
            .findFirst()
            .orElseThrow();
    assertEquals("ls", deltaTool.input());
    assertEquals("run_command", deltaTool.action().kind());
    assertEquals("ls", deltaTool.action().command());
    assertEquals(4, tools.stream().filter(t -> t.callId().equals("call-delta")).count());

    var steps =
        frames.stream()
            .filter(LocalStepFrame.Step.class::isInstance)
            .map(LocalStepFrame.Step.class::cast)
            .toList();
    assertEquals(2, steps.size());
    assertEquals("contract-model", steps.get(0).model());
    assertEquals("high", steps.get(0).effort());
    assertEquals(new LocalStepFrame.Usage(85, 20, 10, 5, 7L), steps.get(0).usage());
    assertEquals(new LocalStepFrame.Context(123, 1000L), steps.get(0).context());
    assertEquals("contract-model", steps.get(1).model());
    assertNull(steps.get(1).effort());

    var jobs =
        frames.stream()
            .filter(LocalStepFrame.Job.class::isInstance)
            .map(LocalStepFrame.Job.class::cast)
            .map(LocalStepFrame.Job::job)
            .toList();
    var task =
        jobs.stream().filter(j -> j.jobId().equals("agent-task")).reduce((a, b) -> b).orElseThrow();
    assertEquals("T".repeat(195) + "🙂".repeat(5), task.title());
    assertEquals(200, task.title().codePoints().count());
    assertEquals("A".repeat(195) + "🙂".repeat(5), task.activity());
    assertEquals(200, task.activity().codePoints().count());
    assertEquals(longTool.callId(), task.callId());
    assertEquals("r".repeat(16380) + "\uFFFD".repeat(4), task.report());
    assertEquals("task\uFFFDerror", task.error());
    assertEquals("FAILED", task.status());
    assertEquals("task-model", task.model());
    assertFalse(task.stoppable());
    var nativeJob =
        jobs.stream().filter(j -> j.jobId().equals("native-job")).reduce((a, b) -> b).orElseThrow();
    assertEquals("researcher", nativeJob.agent());
    assertEquals(4, nativeJob.turns());
    assertEquals(6, nativeJob.toolCalls());
    assertEquals("child-model", nativeJob.model());
    assertEquals(longTool.callId(), nativeJob.callId());
    assertEquals("COMPLETED", nativeJob.status());
    assertFalse(nativeJob.stoppable());
    assertEquals("T".repeat(195) + "🙂".repeat(5), nativeJob.title());
    assertEquals("A".repeat(195) + "🙂".repeat(5), nativeJob.activity());
    assertEquals("r".repeat(16380) + "\uFFFD".repeat(4), nativeJob.report());

    var closes =
        projection.actions().stream()
            .filter(LocalStepAction.CloseStep.class::isInstance)
            .map(LocalStepAction.CloseStep.class::cast)
            .toList();
    assertEquals(2, closes.size());
    assertEquals("contract-model", closes.get(0).model());
    assertEquals("high", closes.get(0).effort());
    assertNull(closes.get(1).effort());
    assertEquals(123L, closes.get(0).nativeStep().contextTokens());
    assertEquals(1000L, closes.get(0).nativeStep().contextWindow());
    assertNull(closes.get(0).nativeStep().costAmount());
    assertNull(closes.get(0).nativeStep().costCurrency());
    assertFalse(closes.get(0).nativeStep().truncated());
    assertFalse(closes.get(0).truncated());
    assertEquals(85L, closes.get(0).usage().inputTokens());
    assertEquals(20L, closes.get(0).usage().outputTokens());
    assertEquals(10L, closes.get(0).usage().cacheReadTokens());
    assertEquals(5L, closes.get(0).usage().cacheWriteTokens());
    assertEquals(7L, closes.get(0).usage().reasoningTokens());
    assertEquals(
        List.of(ToolResultStatus.SUCCEEDED, ToolResultStatus.FAILED, ToolResultStatus.SUCCEEDED),
        closes.get(0).results().stream().map(LocalStepAction.ToolOutcome::status).toList());
    var firstToolDetails =
        HarnessJson.STRICT_DECIMAL.readTree(closes.get(0).results().get(0).content().detailsJson());
    assertEquals(-1073741819, firstToolDetails.path("exitCode").asInt());
    assertEquals(32, firstToolDetails.path("fileChanges").size());
    assertEquals("modified", firstToolDetails.path("fileChanges").get(1).path("status").asString());
    assertEquals(false, firstToolDetails.path("truncated").asBoolean());
    assertEquals(16384, firstToolDetails.path("bytes").asInt());
    assertEquals(1, firstToolDetails.path("images").asInt());
    for (var content : closes.get(0).contents()) {
      if (content instanceof ToolCallMessageContent call) {
        assertFalse(call.argumentsJson().contains("\0"));
      }
    }

    var compaction =
        projection.actions().stream()
            .filter(LocalStepAction.WriteCompaction.class::isInstance)
            .map(LocalStepAction.WriteCompaction.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals("auto", compaction.frame().trigger());
    assertNull(compaction.frame().preTokens());
    assertNull(compaction.frame().postTokens());
    assertNull(compaction.frame().durationMs());

    var receipts =
        projection.actions().stream()
            .filter(LocalStepAction.WriteReceipt.class::isInstance)
            .map(LocalStepAction.WriteReceipt.class::cast)
            .map(LocalStepAction.WriteReceipt::receipt)
            .toList();
    assertEquals(2, receipts.size());
    assertEquals("agent-task", receipts.get(0).jobId());
    assertEquals(JobStatus.FAILED, receipts.get(0).status());
    assertEquals("T".repeat(195) + "🙂".repeat(5), receipts.get(0).title());
    assertEquals(longTool.callId(), receipts.get(0).toolCallId());
    assertEquals("r".repeat(16380) + "\uFFFD".repeat(4), receipts.get(0).report());
    assertEquals("task\uFFFDerror", receipts.get(0).error());
    assertEquals("native-job", receipts.get(1).jobId());
    assertEquals(JobStatus.COMPLETED, receipts.get(1).status());
    assertEquals(longTool.callId(), receipts.get(1).toolCallId());
    assertEquals("r".repeat(16380) + "\uFFFD".repeat(4), receipts.get(1).report());

    var ended = (LocalStepFrame.Ended) frames.getLast();
    assertEquals("completed", ended.outcome().kind());
    assertEquals("done", ended.outcome().code());
    assertEquals("finished", ended.outcome().message());
    assertEquals(
        ended.outcome(), ((LocalStepAction.Finish) projection.actions().getLast()).outcome());
  }

  @ParameterizedTest
  @MethodSource("scenarios")
  void missingContinuousSegmentStillFinishes(JsonNode scenario) {
    var frames = new ArrayList<>(frames(scenario));
    var random = new Random(110);
    int from = random.nextInt(frames.size() - 1);
    int length = 1 + random.nextInt(frames.size() - 1 - from);
    frames.subList(from, from + length).clear();
    var p = project(scenario.path("runtime").asString(), frames);
    assertInstanceOf(LocalStepAction.Finish.class, p.actions().getLast());
    new LocalActionEntryPath().convert(p.actions());
  }
}
