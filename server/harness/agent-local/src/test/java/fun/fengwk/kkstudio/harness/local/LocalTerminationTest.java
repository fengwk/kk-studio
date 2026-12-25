package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;

import java.util.List;

class LocalTerminationTest {
  @Test
  void acceptedInputsAreNeverDiscardedAtEnd() {
    for (String kind : List.of("completed", "aborted", "failed", "handled")) {
      var c =
          LocalStepGapViewTest.run(
                  LocalStepProjectorTest.session(),
                  new LocalStepFrame.Input("e", 2, "steer:1"),
                  new LocalStepFrame.Input("e", 3, "steer:2"))
              .checkpoint();
      var p = LocalStepGapViewTest.P.apply(c, LocalStepGapViewTest.end(4, kind));
      var recovered =
          LocalStepGapViewTest.P.apply(
              LocalStepCheckpoint.fromJson(
                  c.toJson(),
                  false,
                  c.nativeSession() == null ? null : c.nativeSession().nativeSessionId()),
              LocalStepGapViewTest.end(4, kind));
      assertEquals(p, recovered);
      assertEquals(
          new LocalStepAction.Opening.SteerInputs(List.of("steer:1", "steer:2")),
          ((LocalStepAction.OpenStep) p.actions().getFirst()).opening());
      var close = (LocalStepAction.CloseStep) p.actions().get(1);
      assertEquals(
          kind.equals("aborted")
              ? LocalStepAction.StepOutcome.STOPPED
              : LocalStepAction.StepOutcome.FAILED,
          close.outcome());
      assertEquals(kind.equals("aborted") ? null : "LOCAL_INPUT_UNANSWERED", close.errorCode());
      assertEquals(3, p.actions().size());
      new LocalActionEntryPath().convert(p.actions());
    }
  }

  @Test
  void terminateClosesPrefixAndKeepsDaemonCursor() {
    for (String kind : List.of("aborted", "failed")) {
      var c =
          LocalStepGapViewTest.run(
                  LocalStepProjectorTest.session(),
                  LocalStepGapViewTest.tool(2, "started", null),
                  LocalStepGapViewTest.job(3))
              .checkpoint();
      var outcome =
          new LocalStepFrame.Outcome(kind, "LOCAL_PROTOCOL_ERROR", "Invalid native frame.");
      var p = LocalStepGapViewTest.P.terminate(c, outcome);
      assertEquals(
          p,
          LocalStepGapViewTest.P.terminate(
              LocalStepCheckpoint.fromJson(
                  c.toJson(),
                  false,
                  c.nativeSession() == null ? null : c.nativeSession().nativeSessionId()),
              outcome));
      assertEquals(c.lastSeq(), p.checkpoint().lastSeq());
      assertEquals(c.streamEpoch(), p.checkpoint().streamEpoch());
      assertFalse(p.checkpoint().gapSeen());
      assertTrue(p.checkpoint().ended());
      var close = (LocalStepAction.CloseStep) p.actions().getFirst();
      assertEquals(
          kind.equals("aborted") ? ToolResultStatus.CANCELLED : ToolResultStatus.UNKNOWN,
          close.results().getFirst().status());
      assertEquals(!kind.equals("aborted"), close.nativeStep().truncated());
      assertTrue(p.checkpoint().liveJobs().isEmpty());
      assertTrue(LocalStepGapViewTest.P.terminate(p.checkpoint(), outcome).actions().isEmpty());
    }
    var empty =
        LocalStepGapViewTest.P.terminate(
            LocalStepCheckpoint.initial(),
            new LocalStepFrame.Outcome("failed", "LOCAL_START_REJECTED", "Rejected."));
    assertTrue(empty.checkpoint().ended());
    assertEquals(0, empty.checkpoint().lastSeq());
    new LocalActionEntryPath().convert(empty.actions());
  }

  @Test
  void aFailedEndInsideAStepSettlesItAndKeepsTheReportedCause() {
    // Daemon 重启或原生进程中途退出时，结束帧直接落在未完成的步骤里，不能当成协议错误掩盖原因。
    var checkpoint =
        LocalStepGapViewTest.run(
                LocalStepProjectorTest.session(),
                LocalStepGapViewTest.tool(2, "started", null),
                LocalStepGapViewTest.job(3))
            .checkpoint();
    var p =
        LocalStepGapViewTest.P.apply(
            checkpoint,
            new LocalStepFrame.Ended(
                checkpoint.streamEpoch(),
                4,
                new LocalStepFrame.Outcome("failed", "runtime_exited", "bridge exited")));
    var closes = LocalStepGapViewTest.closes(p);
    assertEquals(2, closes.size());
    assertEquals(ToolResultStatus.UNKNOWN, closes.getFirst().results().getFirst().status());
    assertTrue(closes.getFirst().nativeStep().truncated());
    assertEquals("RUNTIME_EXITED", closes.getLast().errorCode());
    assertEquals("bridge exited", closes.getLast().errorMessage());
    assertTrue(p.checkpoint().ended());
    assertEquals(4, p.checkpoint().lastSeq());
    assertTrue(p.checkpoint().liveJobs().isEmpty());
  }

  @Test
  void gapFlagsSurviveRecoveryAndMakeAllRecordedPathsLegal() {
    var p =
        LocalStepGapViewTest.run(
            LocalStepProjectorTest.session(),
            LocalStepGapViewTest.text(2, 1),
            LocalStepGapViewTest.text(4, 1),
            LocalStepGapViewTest.step(5, 1, true),
            LocalStepGapViewTest.text(6, 3),
            LocalStepGapViewTest.step(7, 3, false),
            LocalStepGapViewTest.end(8, "completed"));
    var closes = LocalStepGapViewTest.closes(p);
    assertTrue(closes.getFirst().nativeStep().truncated());
    assertFalse(closes.getFirst().nativeStep().gapBefore());
    assertTrue(closes.getLast().nativeStep().gapBefore());
    assertFalse(closes.getLast().nativeStep().truncated());
    new LocalActionEntryPath().convert(p.actions());
  }
}
