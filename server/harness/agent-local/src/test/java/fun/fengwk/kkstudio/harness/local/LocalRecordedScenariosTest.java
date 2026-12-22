package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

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
      b = LocalStepCheckpoint.fromJson(y.checkpoint().toJson());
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
        assertEquals("SUCCEEDED", result.status().name());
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
    // A standalone gap notice has no supported Entry kind: CUSTOM_MESSAGE is turn-scoped.
    // Do not label it TASK_BUDGET (a different fact), or weaken the production validator.
    if (p.actions().stream().anyMatch(LocalStepAction.WriteGapNotice.class::isInstance)) {
      var conflict =
          assertThrows(
              IllegalArgumentException.class,
              () -> new LocalActionEntryPath().convert(p.actions()));
      assertEquals("CUSTOM_MESSAGE entry must be inside an open TURN_START", conflict.getMessage());
    } else {
      new LocalActionEntryPath().convert(p.actions());
    }
  }
}
