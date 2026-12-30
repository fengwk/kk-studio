package fun.fengwk.kkstudio.platform.harness.realtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadLimits;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** PostgresqlRealtimeEventSink payload and NotificationBus publication contract. */
class PostgresqlRealtimeEventSinkTest {

  private static final Instant NOW = Instant.parse("2026-08-05T00:00:00Z");
  private static final UUID ORIGIN = new UUID(0, 900L);
  private static final String TOPIC = "harness_realtime";

  private final RealtimeNotificationCodec codec = new RealtimeNotificationCodec();
  private final RealtimePayloadBuffer payloadBuffer = new RealtimePayloadBuffer();

  /** Small events publish a canonical event envelope on the realtime topic. */
  @Test
  void appendPublishesCanonicalEventThroughNotificationBus() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    RealtimeEvent.ModelDelta event = modelDelta("hello");

    sink.append(event);

    assertEquals(List.of(TOPIC), bus.topics);
    RealtimeNotificationCodec.Envelope.Event notification =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Event.class, codec.decode(bus.payloads.getFirst()));
    assertEquals(ORIGIN, notification.originNodeId());
    assertEquals(event, notification.event());
  }

  /** Oversized events publish a small reference while retaining the complete canonical payload. */
  @Test
  void oversizedEventIsReplacedWithSmallReferenceAndKeptCompleteInBuffer() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    RealtimeEvent.ModelDelta event = modelDelta("界".repeat(3000));
    String canonical = codec.encodeEventPayload(event);
    assertTrue(
        canonical.getBytes(StandardCharsets.UTF_8).length
            > PostgresqlRealtimeEventSink.MAX_NOTIFICATION_BYTES);

    sink.append(event);

    RealtimeNotificationCodec.Envelope.Reference notification =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Reference.class,
            codec.decode(bus.payloads.getFirst()));
    assertEquals(ORIGIN, notification.originNodeId());
    assertEquals(event.threadId(), notification.threadId());
    String stored = payloadBuffer.get(notification.payloadId()).orElseThrow();
    assertEquals(canonical, stored);
    assertTrue(
        bus.payloads.getFirst().getBytes(StandardCharsets.UTF_8).length
            <= PostgresqlRealtimeEventSink.MAX_NOTIFICATION_BYTES);
  }

  /** An event above the owner buffer limit explicitly degrades to RESYNC rather than truncating. */
  @Test
  void eventAboveBufferSingleEventLimitDegradesToUnavailableResync() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    RealtimeEvent.ModelDelta event = modelDelta("界".repeat(RealtimePayloadLimits.MAX_EVENT_BYTES));

    sink.append(event);

    RealtimeNotificationCodec.Envelope.Resync notification =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Resync.class, codec.decode(bus.payloads.getFirst()));
    assertEquals(PostgresqlRealtimeEventSink.PAYLOAD_UNAVAILABLE_REASON, notification.reason());
  }

  /** A notification exactly at the UTF-8 byte limit remains a full EVENT envelope. */
  @Test
  void eventAtNotificationByteLimitIsStillSentAsEvent() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    int emptyEventBytes =
        codec.encodeEvent(ORIGIN, modelDelta("")).getBytes(StandardCharsets.UTF_8).length;
    RealtimeEvent.ModelDelta event =
        modelDelta(
            "a".repeat(PostgresqlRealtimeEventSink.MAX_NOTIFICATION_BYTES - emptyEventBytes));
    assertEquals(
        PostgresqlRealtimeEventSink.MAX_NOTIFICATION_BYTES,
        codec.encodeEvent(ORIGIN, event).getBytes(StandardCharsets.UTF_8).length);

    sink.append(event);

    RealtimeNotificationCodec.Envelope.Event notification =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Event.class, codec.decode(bus.payloads.getFirst()));
    assertEquals(event, notification.event());
  }

  /**
   * TOOL_PARTIAL and MODEL_DELTA both publish canonical event envelopes without losing the event
   * ID.
   */
  @Test
  void appendPublishesCanonicalToolPartialEvent() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    RealtimeEvent.ToolPartial event = toolPartial(new UUID(0, 99L));

    sink.append(event);

    assertEquals(List.of(TOPIC), bus.topics);
    RealtimeNotificationCodec.Envelope.Event notification =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Event.class, codec.decode(bus.payloads.getFirst()));
    assertEquals(event, notification.event());
    assertEquals(new UUID(0, 99L), ((RealtimeEvent.ToolPartial) notification.event()).eventId());
  }

  /** Publication failures propagate to the existing Runtime append boundary. */
  @Test
  void notificationBusFailurePropagates() {
    IllegalStateException failure = new IllegalStateException("publication unavailable");
    NotificationBus bus =
        new RecordingNotificationBus() {
          @Override
          public void publish(String topic, String payload) {
            throw failure;
          }
        };
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);

    assertEquals(
        failure, assertThrows(IllegalStateException.class, () -> sink.append(modelDelta("x"))));
  }

  /** An empty appendAll must not invoke either NotificationBus publication method. */
  @Test
  void appendAllWithEmptyListDoesNotPublish() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);

    sink.appendAll(List.of());

    assertEquals(0, bus.publishCalls);
    assertEquals(0, bus.publishAllCalls);
  }

  /**
   * Each batch is a single ordered publishAll call containing independent canonical event
   * envelopes.
   */
  @Test
  void appendAllPublishesEveryEnvelopeInOneOrderedCall() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    List<RealtimeEvent> events = new ArrayList<>();
    for (int i = 1; i <= 5; i++) {
      events.add(modelDelta("d" + i));
    }

    sink.appendAll(events);

    assertEquals(0, bus.publishCalls);
    assertEquals(1, bus.publishAllCalls);
    assertEquals(List.of(TOPIC), bus.topics);
    assertPayloadsMatch(bus.payloads, events);
  }

  /**
   * A single oversized event is replaced with a reference without changing neighboring envelopes or
   * order.
   */
  @Test
  void appendAllDegradesOnlyTheOversizedEventWithinTheBatch() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    RealtimeEvent.ModelDelta oversized = modelDelta("界".repeat(3000));
    RealtimeEvent.ModelDelta normal = modelDelta("small");

    sink.appendAll(List.of(normal, oversized));

    assertEquals(1, bus.publishAllCalls);
    assertEquals(2, bus.payloads.size());
    RealtimeNotificationCodec.Envelope.Event first =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Event.class, codec.decode(bus.payloads.get(0)));
    assertEquals(normal, first.event());
    RealtimeNotificationCodec.Envelope.Reference second =
        assertInstanceOf(
            RealtimeNotificationCodec.Envelope.Reference.class, codec.decode(bus.payloads.get(1)));
    assertEquals(oversized.threadId(), second.threadId());
    assertEquals(
        codec.encodeEventPayload(oversized), payloadBuffer.get(second.payloadId()).orElseThrow());
  }

  /** Event-count overflow divides the notification list into bounded ordered publishAll calls. */
  @Test
  void appendAllSplitsBatchesByEventCountBound() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    int total = PostgresqlRealtimeEventSink.MAX_BATCH_EVENTS + 1;
    List<RealtimeEvent> events = new ArrayList<>();
    for (int i = 1; i <= total; i++) {
      events.add(modelDelta("d" + i));
    }

    sink.appendAll(events);

    assertEquals(2, bus.publishAllCalls);
    assertEquals(List.of(PostgresqlRealtimeEventSink.MAX_BATCH_EVENTS, 1), bus.batchSizes);
    assertPayloadsMatch(bus.payloads, events);
  }

  /** Encoded-byte overflow also chunks calls without exceeding count or byte bounds. */
  @Test
  void appendAllSplitsBatchesByEncodedByteBound() {
    RecordingNotificationBus bus = new RecordingNotificationBus();
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);
    String filler = "帧".repeat(2300);
    int total = 40;
    List<RealtimeEvent> events = new ArrayList<>();
    for (int i = 0; i < total; i++) {
      events.add(modelDelta(filler + i));
    }
    int singleEventBytes =
        codec.encodeEvent(ORIGIN, events.getFirst()).getBytes(StandardCharsets.UTF_8).length;
    assertTrue(singleEventBytes <= PostgresqlRealtimeEventSink.MAX_NOTIFICATION_BYTES);
    assertTrue((long) singleEventBytes * total > PostgresqlRealtimeEventSink.MAX_BATCH_BYTES);
    assertTrue(total < PostgresqlRealtimeEventSink.MAX_BATCH_EVENTS);

    sink.appendAll(events);

    assertEquals(2, bus.publishAllCalls);
    assertEquals(total, bus.payloads.size());
    assertTrue(bus.batchSizes.getFirst() < total);
    int offset = 0;
    for (int chunkSize : bus.batchSizes) {
      assertTrue(chunkSize < PostgresqlRealtimeEventSink.MAX_BATCH_EVENTS);
      int bytes =
          bus.payloads.subList(offset, offset + chunkSize).stream()
              .mapToInt(payload -> payload.getBytes(StandardCharsets.UTF_8).length)
              .sum();
      assertTrue(bytes <= PostgresqlRealtimeEventSink.MAX_BATCH_BYTES);
      offset += chunkSize;
    }
    assertPayloadsMatch(bus.payloads, events);
  }

  /** Batch publication failures propagate without being swallowed. */
  @Test
  void appendAllPublicationFailurePropagates() {
    IllegalStateException failure = new IllegalStateException("batch publication unavailable");
    NotificationBus bus =
        new RecordingNotificationBus() {
          @Override
          public void publishAll(String topic, List<String> payloads) {
            throw failure;
          }
        };
    PostgresqlRealtimeEventSink sink =
        new PostgresqlRealtimeEventSink(bus, codec, ORIGIN, payloadBuffer);

    assertEquals(
        failure,
        assertThrows(
            IllegalStateException.class,
            () -> sink.appendAll(List.of(modelDelta("a"), modelDelta("b")))));
  }

  private static void assertPayloadsMatch(List<String> payloads, List<RealtimeEvent> events) {
    assertEquals(events.size(), payloads.size());
    RealtimeNotificationCodec codec = new RealtimeNotificationCodec();
    for (int i = 0; i < events.size(); i++) {
      RealtimeNotificationCodec.Envelope.Event notification =
          assertInstanceOf(
              RealtimeNotificationCodec.Envelope.Event.class, codec.decode(payloads.get(i)));
      assertEquals(events.get(i), notification.event(), "input order at index " + i);
    }
  }

  private static RealtimeEvent.ModelDelta modelDelta(String text) {
    return new RealtimeEvent.ModelDelta(
        id(1L), id(42L), 1, 1L, new ProviderStreamEvent.TextDelta(text), NOW);
  }

  private static RealtimeEvent.ToolPartial toolPartial(UUID eventId) {
    return new RealtimeEvent.ToolPartial(
        id(1L),
        id(42L),
        1,
        eventId,
        new ToolResult("call-1", List.of(new TextResultContent("partial")), false, "{}"),
        NOW);
  }

  private static class RecordingNotificationBus implements NotificationBus {

    private final List<String> topics = new ArrayList<>();
    private final List<String> payloads = new ArrayList<>();
    private final List<Integer> batchSizes = new ArrayList<>();
    private int publishCalls;
    private int publishAllCalls;

    @Override
    public void publish(String topic, String payload) {
      publishCalls++;
      topics.add(topic);
      payloads.add(payload);
    }

    @Override
    public void publishAll(String topic, List<String> payloads) {
      publishAllCalls++;
      topics.add(topic);
      batchSizes.add(payloads.size());
      this.payloads.addAll(payloads);
    }

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
      throw new UnsupportedOperationException("publisher fixture");
    }
  }
}
