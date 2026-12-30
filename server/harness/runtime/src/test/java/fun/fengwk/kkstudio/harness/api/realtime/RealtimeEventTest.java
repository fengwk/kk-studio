package fun.fengwk.kkstudio.harness.api.realtime;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 有损 realtime event 必须保留足够的 durable identity，以支持 snapshot-first 过滤。 */
class RealtimeEventTest {

  @Test
  void modelDeltaExposesInvocationAttemptIdentity() {
    Instant createdAt = Instant.parse("2026-07-23T00:00:00Z");
    RealtimeEvent.ModelDelta event =
        new RealtimeEvent.ModelDelta(
            TestIds.id(1L),
            TestIds.id(2L),
            3,
            4L,
            new ProviderStreamEvent.TextDelta("delta"),
            createdAt);

    assertEquals(TestIds.id(1L), event.threadId());
    assertEquals(
        TestIds.id(2L), event.modelInvocationId());
    assertEquals(3, event.attempt());
    assertEquals(4L, event.sequence());
    assertEquals(createdAt, event.createdAt());
  }

  @Test
  void modelDeltaRejectsInvalidDurableIdentity() {
    ProviderStreamEvent delta = new ProviderStreamEvent.TextDelta("delta");
    Instant now = Instant.parse("2026-07-23T00:00:00Z");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RealtimeEvent.ModelDelta(
                TestIds.id(1L),
                TestIds.id(2L),
                0,
                1L,
                delta,
                now));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RealtimeEvent.ModelDelta(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                0L,
                delta,
                now));
    assertThrows(
        NullPointerException.class,
        () ->
            new RealtimeEvent.ModelDelta(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                1L,
                null,
                now));
    assertThrows(
        NullPointerException.class,
        () ->
            new RealtimeEvent.ModelDelta(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                1L,
                delta,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RealtimeEvent.ModelDelta(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                1L,
                delta,
                now.plusNanos(1)));
  }

  @Test
  void modelCheckpointExposesInvocationAttemptAndSequence() {
    Instant createdAt = Instant.parse("2026-07-23T00:00:00Z");
    RealtimeEvent.ModelCheckpoint event =
        new RealtimeEvent.ModelCheckpoint(
            TestIds.id(1L),
            TestIds.id(2L),
            3,
            9L,
            createdAt);

    assertEquals(
        TestIds.id(2L), event.modelInvocationId());
    assertEquals(3, event.attempt());
    assertEquals(9L, event.sequence());
    assertEquals(createdAt, event.createdAt());
  }

  @Test
  void modelCheckpointRejectsInvalidIdentity() {
    Instant now = Instant.parse("2026-07-23T00:00:00Z");
    Long threadId = TestIds.id(1L);
    Long invocationId = TestIds.id(2L);

    assertThrows(
        IllegalArgumentException.class,
        () -> new RealtimeEvent.ModelCheckpoint(threadId, invocationId, 0, 1L, now));
    assertThrows(
        IllegalArgumentException.class,
        () -> new RealtimeEvent.ModelCheckpoint(threadId, invocationId, 1, 0L, now));
    assertThrows(
        NullPointerException.class,
        () -> new RealtimeEvent.ModelCheckpoint(null, invocationId, 1, 1L, now));
    assertThrows(
        NullPointerException.class,
        () -> new RealtimeEvent.ModelCheckpoint(threadId, null, 1, 1L, now));
    assertThrows(
        NullPointerException.class,
        () -> new RealtimeEvent.ModelCheckpoint(threadId, invocationId, 1, 1L, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new RealtimeEvent.ModelCheckpoint(threadId, invocationId, 1, 1L, now.plusNanos(1)));
  }

  @Test
  void toolPartialExposesIdentityAndRejectsInvalidValues() {
    Instant now = Instant.parse("2026-07-23T00:00:00Z");
    UUID eventId = UUID.fromString("00000000-0000-0000-0000-0000000000ff");
    ToolResult partial =
        new ToolResult("call-1", List.of(new TextResultContent("partial")), false, "{}");
    RealtimeEvent.ToolPartial event =
        new RealtimeEvent.ToolPartial(
            TestIds.id(1L),
            TestIds.id(2L),
            3,
            eventId,
            partial,
            now);

    assertEquals(TestIds.id(2L), event.toolInvocationId());
    assertEquals(eventId, event.eventId());
    assertEquals(now, event.createdAt());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RealtimeEvent.ToolPartial(
                TestIds.id(1L),
                TestIds.id(2L),
                0,
                eventId,
                partial,
                now));
    // eventId 是投影事件自身的 identity：缺失即拒绝。
    assertThrows(
        NullPointerException.class,
        () ->
            new RealtimeEvent.ToolPartial(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                null,
                partial,
                now));
    assertThrows(
        NullPointerException.class,
        () ->
            new RealtimeEvent.ToolPartial(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                eventId,
                null,
                now));
    assertThrows(
        NullPointerException.class,
        () ->
            new RealtimeEvent.ToolPartial(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                eventId,
                partial,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RealtimeEvent.ToolPartial(
                TestIds.id(1L),
                TestIds.id(2L),
                1,
                eventId,
                partial,
                now.plusNanos(1)));
  }
}
