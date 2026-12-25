package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.util.*;

class LocalStepGapViewTest {
  static final LocalStepProjector P = new LocalStepProjector(new UUID(0, 1), "pi");
  static final String QUESTION_JSON =
      "{\"questions\":[{\"id\":\"q\",\"question\":\"choose\",\"allowOther\":true,\"multiSelect\":false,\"secret\":false}]}";

  static LocalStepFrame text(long seq, int step) {
    return new LocalStepFrame.Text("e", seq, step, "x");
  }

  static LocalStepFrame step(long seq, int step, boolean more) {
    return new LocalStepFrame.Step("e", seq, step, more, null, null, null, null, null, null, false);
  }

  static LocalStepFrame end(long seq, String kind) {
    return new LocalStepFrame.Ended("e", seq, new LocalStepFrame.Outcome(kind, null, null));
  }

  static LocalStepFrame tool(long seq, String state, String result) {
    return new LocalStepFrame.Tool(
        "e",
        seq,
        1,
        "c",
        state,
        "bash",
        new LocalStepFrame.Action("run_command", "ls", null, "ls", null),
        "[]",
        null,
        result,
        new LocalStepFrame.Output("out", 0, 0, false, 3),
        0,
        List.of(new LocalStepFrame.FileChange("a", "modified")));
  }

  static LocalStepFrame job(long seq) {
    return new LocalStepFrame.Job(
        "e",
        seq,
        new LocalStepFrame.JobData(
            "j",
            "SHELL",
            "RUNNING",
            "Job",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            "2026-01-01T00:00:00Z",
            null,
            true));
  }

  /** Explicit cursors are preserved; compare checkpoint, actions and views after every restart. */
  static LocalStepProjector.Projection run(LocalStepFrame... frames) {
    var a = LocalStepCheckpoint.initial();
    var b = a;
    var actions = new ArrayList<LocalStepAction>();
    for (var f : frames) {
      var x = P.apply(a, f);
      var y = P.apply(b, f);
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

  static List<LocalStepAction.CloseStep> closes(LocalStepProjector.Projection p) {
    return p.actions().stream()
        .filter(LocalStepAction.CloseStep.class::isInstance)
        .map(LocalStepAction.CloseStep.class::cast)
        .toList();
  }

  @Test
  void gapsInTextAndToolsPreservePrefix() {
    for (var content : List.of(text(2, 1), tool(2, "started", null))) {
      var p =
          run(
              LocalStepProjectorTest.session(),
              content,
              text(4, 1),
              new LocalStepFrame.Thinking("e", 6, 1, "lost"),
              tool(8, "ended", "ok"),
              step(9, 1, true),
              text(10, 5),
              step(11, 5, false),
              end(12, "completed"));
      assertTrue(p.checkpoint().gapSeen());
      assertEquals(2, closes(p).size());
      var c = closes(p).getFirst();
      assertTrue(c.nativeStep().truncated());
      assertTrue(c.continues());
      assertEquals(5, p.checkpoint().lastClosedStep());
      if (content instanceof LocalStepFrame.Tool) {
        assertEquals(ToolResultStatus.UNKNOWN, c.results().getFirst().status());
      } else {
        assertEquals(List.of(new TextMessageContent("x")), c.contents());
      }
      assertFalse(p.checkpoint().realigning());
    }
  }

  @Test
  void pendingStepClosesNormallyAndBoundaryResynchronizes() {
    var p =
        run(
            LocalStepProjectorTest.session(),
            text(2, 1),
            step(3, 1, false),
            new LocalStepFrame.Resumed("e", 5),
            text(6, 4),
            step(7, 4, false),
            end(8, "completed"));
    assertFalse(closes(p).getFirst().nativeStep().truncated());
    assertFalse(closes(p).getFirst().continues());
    assertTrue(p.checkpoint().gapSeen());
    var between =
        run(
            LocalStepProjectorTest.session(),
            text(2, 1),
            step(3, 1, true),
            new LocalStepFrame.Input("e", 5, "a"),
            text(6, 6),
            step(7, 6, false),
            end(8, "completed"));
    assertTrue(between.checkpoint().gapSeen());
    assertEquals(6, between.checkpoint().lastClosedStep());
  }

  @Test
  void waitingGapAndMissingJobTerminal() {
    assertTrue(
        run(
                LocalStepProjectorTest.session(),
                step(2, 1, true),
                new LocalStepFrame.Waiting("e", 4, 99))
            .checkpoint()
            .waiting());
    var p =
        run(
            LocalStepProjectorTest.session(),
            job(2),
            new LocalStepFrame.Waiting("e", 3, 1),
            new LocalStepFrame.Resumed("e", 5),
            end(6, "completed"));
    assertTrue(p.checkpoint().gapSeen());
    assertTrue(p.checkpoint().liveJobs().isEmpty());
    assertEquals(
        1, p.actions().stream().filter(LocalStepAction.WriteReceipt.class::isInstance).count());
    var checkpoint =
        run(LocalStepProjectorTest.session(), job(2), new LocalStepFrame.Waiting("e", 3, 99))
            .checkpoint();
    var view = LocalStepView.from(checkpoint);
    assertTrue(checkpoint.waiting());
    assertEquals(1, view.jobs().size());
  }

  @Test
  void missingSessionFirstStepAndFinalStep() {
    var p = run(text(3, 2), step(4, 2, true), text(5, 7), step(6, 7, false), end(7, "completed"));
    assertNull(p.checkpoint().nativeSession());
    assertNull(closes(p).getFirst().nativeStep().model());
    assertTrue(p.checkpoint().gapSeen());
    var first =
        p.actions().stream()
            .filter(LocalStepAction.OpenStep.class::isInstance)
            .map(LocalStepAction.OpenStep.class::cast)
            .findFirst()
            .orElseThrow();
    assertInstanceOf(LocalStepAction.Opening.Continuation.class, first.opening());
    var initial =
        run(new LocalStepFrame.Resumed("e", 3), text(4, 8), step(5, 8, false), end(6, "completed"));
    assertInstanceOf(
        LocalStepAction.Opening.InitialInput.class,
        ((LocalStepAction.OpenStep) initial.actions().get(1)).opening());
    var failed = run(LocalStepProjectorTest.session(), text(3, 1), end(4, "completed"));
    assertEquals("HISTORY_GAP", closes(failed).getLast().errorCode());
    assertEquals("failed", ((LocalStepAction.Finish) failed.actions().getLast()).outcome().kind());
    assertEquals(LocalStepAction.StepOutcome.FAILED, closes(failed).getLast().outcome());
    assertTrue(
        closes(run(LocalStepProjectorTest.session(), text(3, 1), end(4, "aborted"))).isEmpty());
  }

  @Test
  void separateGapsAndUnaffectedFacts() {
    var q = new LocalStepFrame.Question("e", 5, "q", QUESTION_JSON);
    var p =
        run(
            LocalStepProjectorTest.session(),
            text(3, 1),
            job(4),
            q,
            step(6, 1, false),
            text(8, 2),
            new LocalStepFrame.Compaction("e", 9, "native", null, null, null),
            text(10, 9),
            step(11, 9, false),
            end(12, "completed"));
    assertTrue(p.checkpoint().gapSeen());
    var aligning =
        run(
            LocalStepProjectorTest.session(),
            job(3),
            new LocalStepFrame.Question("e", 5, "q", QUESTION_JSON));
    assertNotNull(aligning.checkpoint().question());
    assertTrue(aligning.checkpoint().realigning());
    assertThrows(
        LocalStepProtocol.ProtocolException.class,
        () -> P.apply(aligning.checkpoint(), new LocalStepFrame.Resumed("different", 6)));
  }

  @Test
  void viewsShareToolMappingAndPendingContents() {
    var running =
        run(
            LocalStepProjectorTest.session(),
            text(2, 1),
            new LocalStepFrame.Thinking("e", 3, 1, "h"),
            tool(4, "started", null));
    var view = LocalStepView.from(running.checkpoint());
    assertEquals(3, view.contents().size());
    assertInstanceOf(LocalStepView.Text.class, view.contents().getFirst());
    assertInstanceOf(LocalStepView.Thinking.class, view.contents().get(1));
    var active = (LocalStepView.Tool) view.contents().getLast();
    assertNull(active.status());
    assertNull(active.resultText());
    assertEquals("{\"input\":\"[]\"}", active.argumentsJson());
    assertEquals("native", active.rendererKey());
    assertNull(active.historyAction());
    var pending = run(LocalStepProjectorTest.session(), tool(2, "ended", "ok"), step(3, 1, false));
    var finished =
        (LocalStepView.Tool) LocalStepView.from(pending.checkpoint()).contents().getFirst();
    assertEquals(ToolResultStatus.SUCCEEDED, finished.status());
    assertEquals("out", finished.resultText());
    var close =
        closes(
                run(
                    LocalStepProjectorTest.session(),
                    tool(2, "ended", "ok"),
                    step(3, 1, false),
                    end(4, "completed")))
            .getFirst();
    assertEquals(finished.detailsJson(), close.results().getFirst().content().detailsJson());
    assertTrue(
        LocalStepView.from(
                run(LocalStepProjectorTest.session(), step(2, 1, false), end(3, "completed"))
                    .checkpoint())
            .contents()
            .isEmpty());
  }

  @Test
  void terminalToolStatesAndEmptyOutputs() {
    for (String result : List.of("ok", "failed", "cancelled", "unknown")) {
      var p = run(LocalStepProjectorTest.session(), tool(2, "ended", result), step(3, 1, false));
      var view = (LocalStepView.Tool) LocalStepView.from(p.checkpoint()).contents().getFirst();
      var closed =
          closes(
                  run(
                      LocalStepProjectorTest.session(),
                      tool(2, "ended", result),
                      step(3, 1, false),
                      end(4, "completed")))
              .getFirst()
              .results()
              .getFirst();
      assertEquals(closed.status(), view.status());
      assertEquals("out", view.resultText());
    }
    var bare =
        new LocalStepFrame.Tool(
            "e",
            2,
            1,
            "c",
            "ended",
            "t",
            new LocalStepFrame.Action("other", null, null, null, null),
            null,
            null,
            "ok",
            null,
            null,
            null);
    var empty =
        closes(run(LocalStepProjectorTest.session(), bare, step(3, 1, false), end(4, "completed")))
            .getFirst();
    assertEquals(
        List.of(new TextMessageContent("")), empty.results().getFirst().content().contents());
    var stopped =
        closes(
                run(
                    LocalStepProjectorTest.session(),
                    tool(2, "started", null),
                    step(3, 1, false),
                    end(4, "aborted")))
            .getFirst();
    assertEquals(
        List.of(new TextMessageContent("Tool execution was cancelled.")),
        stopped.results().getFirst().content().contents());
  }
}
