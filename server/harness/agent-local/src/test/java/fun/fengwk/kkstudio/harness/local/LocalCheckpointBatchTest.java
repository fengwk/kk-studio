package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class LocalCheckpointBatchTest {
  @Test
  void splitsOnSidebandAndDuplicateWithoutTouchingThePersistedPrefix() {
    var projector = new LocalStepProjector("pi");
    var replay =
        projector
            .apply(LocalStepCheckpoint.initial(), LocalStepProjectorTest.session())
            .checkpoint();
    replay = projector.apply(replay, text(2, "old")).checkpoint();
    var prefix = replay.openStep().contents();
    var batch = new LocalCheckpointBatch();
    for (var frame :
        List.of(
            text(3, "a"),
            LocalStepGapViewTest.job(4),
            text(5, "b"),
            text(5, "duplicate"),
            text(6, "c"),
            text(7, "d"))) {
      var next = projector.apply(replay, frame).checkpoint();
      batch.observe(frame, replay, next);
      replay = next;
    }
    var compacted = batch.forStorage(replay);
    var contents = compacted.openStep().contents();
    assertEquals(List.of("old", "a", "b", "cd"), values(contents));
    assertSame(prefix, contents.tail().tail().tail());
    assertEquals(List.of("old", "a", "b", "c", "d"), values(replay.openStep().contents()));
    assertEquals(LocalStepView.from(replay), LocalStepView.from(compacted));
  }

  @Test
  void boundsChunkSizeAndDoesNotCombineSeparateSurrogateHalves() {
    var projector = new LocalStepProjector("pi");
    var checkpoint =
        projector
            .apply(LocalStepCheckpoint.initial(), LocalStepProjectorTest.session())
            .checkpoint();
    var batch = new LocalCheckpointBatch();
    String half = "x".repeat(8192);
    for (var frame :
        List.of(text(2, half), text(3, half), text(4, "x"), text(5, "\uD83D"), text(6, "\uDE42"))) {
      var next = projector.apply(checkpoint, frame).checkpoint();
      batch.observe(frame, checkpoint, next);
      checkpoint = next;
    }
    var compacted = batch.forStorage(checkpoint);
    assertEquals(
        List.of(half + half, "x\uD83D", "\uDE42"), values(compacted.openStep().contents()));
    assertEquals(LocalStepView.from(checkpoint), LocalStepView.from(compacted));
  }

  private static LocalStepFrame.Text text(int seq, String text) {
    return new LocalStepFrame.Text("e", seq, 1, text);
  }

  private static List<String> values(LocalStepCheckpoint.Parts contents) {
    return contents.ordered().stream().map(LocalStepCheckpoint.Part::value).toList();
  }
}
