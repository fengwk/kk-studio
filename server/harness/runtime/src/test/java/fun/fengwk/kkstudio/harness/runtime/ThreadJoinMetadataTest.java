package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;

import java.time.Instant;

class ThreadJoinMetadataTest {
  @Test
  void normalizesTitleAndPreservesMetadataWhenSettling() {
    var join = join("\u00a0 Review\n  implementation \t", "call-1");
    assertEquals("Review implementation", join.title());
    var settled = join.match(TestIds.id(3), null, Instant.EPOCH.plusSeconds(1));
    assertEquals(join.title(), settled.title());
    assertEquals("call-1", settled.toolCallId());
  }

  @Test
  void rejectsMissingOrOversizedMetadata() {
    assertThrows(NullPointerException.class, () -> join(null, null));
    assertThrows(IllegalArgumentException.class, () -> join(" \n ", null));
    assertThrows(IllegalArgumentException.class, () -> join("x".repeat(201), null));
    assertThrows(IllegalArgumentException.class, () -> join("Task", "x".repeat(257)));
    assertEquals(200, join("x".repeat(200), null).title().length());
  }

  @Test
  void rejectsChangingFrozenMetadata() {
    var original = join("Review implementation", "call-1");
    assertThrows(
        IllegalArgumentException.class,
        () -> ThreadJoin.validateTransition(original, join("Different task", "call-1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ThreadJoin.validateTransition(original, join("Review implementation", "call-2")));
  }

  private static ThreadJoin join(String title, String toolCallId) {
    return new ThreadJoin(
        TestIds.id(1),
        TestIds.id(3),
        TestIds.id(2),
        1,
        null,
        0,
        null,
        null,
        null,
        Instant.EPOCH,
        Instant.EPOCH,
        JoinDelivery.NOTIFY_PARENT,
        title,
        toolCallId);
  }
}
