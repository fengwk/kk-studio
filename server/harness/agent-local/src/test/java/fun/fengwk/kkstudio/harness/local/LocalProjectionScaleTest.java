package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.TestIds.id;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

class LocalProjectionScaleTest {
  private final LocalStepProjector projector = new LocalStepProjector("pi");
  private LocalStepCheckpoint checkpoint = LocalStepCheckpoint.initial();
  private long seq;
  private long actions;
  private int tools;
  private int maxJson;

  private void accept(LocalStepFrame frame, int limit) {
    var p = projector.apply(checkpoint, frame);
    checkpoint = p.checkpoint();
    actions += p.actions().size();
    for (var action : p.actions()) {
      if (action instanceof LocalStepAction.CloseStep close) {
        tools += close.results().size();
      }
    }
    int bytes = checkpoint.toJson().toString().getBytes(StandardCharsets.UTF_8).length;
    maxJson = Math.max(maxJson, bytes);
    assertTrue(bytes < limit, "checkpoint exceeded fixed bound");
  }

  private void session() {
    seq = 1;
    accept(LocalStepProjectorTest.session(), 256 * 1024);
  }

  private void tool(int step, int index, int limit) {
    String id = "call-" + step + "-" + index;
    accept(
        new LocalStepFrame.Tool(
            "e",
            ++seq,
            step,
            id,
            "ended",
            "fixture",
            new LocalStepFrame.Action("other", null, null, null, null),
            "{}",
            false,
            "ok",
            null,
            null,
            null),
        limit);
  }

  @Test
  void hundredThousandFragmentsAndTwoThousandToolsInTwoHundredSteps() {
    session();
    for (int step = 1; step <= 200; step++) {
      for (int i = 0; i < 500; i++) {
        accept(new LocalStepFrame.Text("e", ++seq, step, "x"), 256 * 1024);
      }
      for (int i = 0; i < 10; i++) {
        tool(step, i, 256 * 1024);
      }
      boolean continues = step < 200;
      accept(
          new LocalStepFrame.Step(
              "e", ++seq, step, continues, null, null, null, null, null, null, null),
          256 * 1024);
      if (continues) {
        assertNull(checkpoint.openStep());
      } else {
        assertNotNull(checkpoint.pendingClose());
      }
    }
    accept(
        new LocalStepFrame.Ended("e", ++seq, new LocalStepFrame.Outcome("completed", null, null)),
        256 * 1024);
    assertNull(checkpoint.openStep());
    assertEquals(401, actions);
    assertEquals(2000, tools);
    assertTrue(checkpoint.toJson().toString().length() < 2048);
    assertTrue(maxJson > 1000);
  }

  @Test
  void oneMiBAndFiveHundredToolsInOneStep() {
    session();
    for (int i = 0; i < 64; i++) {
      accept(new LocalStepFrame.Text("e", ++seq, 1, "x".repeat(16384)), 3 * 1024 * 1024);
    }
    for (int i = 0; i < 500; i++) {
      tool(1, i, 3 * 1024 * 1024);
    }
    assertEquals(
        checkpoint,
        LocalStepCheckpoint.fromJson(
            checkpoint.toJson(),
            false,
            checkpoint.nativeSession() == null
                ? null
                : checkpoint.nativeSession().nativeSessionId()));
    accept(
        new LocalStepFrame.Step("e", ++seq, 1, false, null, null, null, null, null, null, null),
        3 * 1024 * 1024);
    accept(
        new LocalStepFrame.Ended("e", ++seq, new LocalStepFrame.Outcome("completed", null, null)),
        3 * 1024 * 1024);
    assertEquals(3, actions);
    assertEquals(500, tools);
    assertTrue(checkpoint.toJson().toString().length() < 2048);
  }
}
