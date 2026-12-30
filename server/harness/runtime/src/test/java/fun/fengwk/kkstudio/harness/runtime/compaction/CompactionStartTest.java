package fun.fengwk.kkstudio.harness.runtime.compaction;


import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;

/** Validates the pending and resolved durable compaction turn shapes. */
class CompactionStartTest {

  @Test
  void acceptsPendingAndResolvedRunGroup() {
    CompactionStart pending = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(4L));
    assertNull(pending.childThreadId());
    assertNull(pending.joinInvocationId());
    assertEquals(CompactionMode.SUMMARY, pending.mode());

    CompactionStart nativeRequest = CompactionStart.nativeRequest();
    assertEquals(CompactionMode.NATIVE, nativeRequest.mode());
    assertEquals(CompactionTrigger.USER_REQUEST, nativeRequest.trigger());
    assertNull(nativeRequest.cutEntryId());
    assertNull(nativeRequest.childThreadId());
    assertNull(nativeRequest.joinInvocationId());

    CompactionStart resolved =
        new CompactionStart(
            CompactionMode.SUMMARY, CompactionTrigger.THRESHOLD, id(4L), id(100L), id(101L));

    assertEquals(id(4L), resolved.cutEntryId());
    assertEquals(id(100L), resolved.childThreadId());
    assertEquals(id(101L), resolved.joinInvocationId());
  }

  @Test
  void rejectsNativeShapeWithSummaryMetadataOrNonUserTrigger() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompactionStart(
                CompactionMode.NATIVE, CompactionTrigger.THRESHOLD, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompactionStart(
                CompactionMode.NATIVE, CompactionTrigger.USER_REQUEST, id(3L), null, null));
  }

  @Test
  void rejectsPartialRunGroup() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompactionStart(
                CompactionMode.SUMMARY, CompactionTrigger.THRESHOLD, id(4L), id(100L), null));
  }
}
