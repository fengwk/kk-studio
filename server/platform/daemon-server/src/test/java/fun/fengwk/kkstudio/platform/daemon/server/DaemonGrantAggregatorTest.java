package fun.fengwk.kkstudio.platform.daemon.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantUpdate;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.util.List;
import java.util.UUID;

class DaemonGrantAggregatorTest {
  private static final EnvironmentId ENVIRONMENT = EnvironmentId.of(9114L);
  private static final String INSTANCE = "daemon-instance";
  private static final DaemonGrantRegistry.Owner OWNER =
      new DaemonGrantRegistry.Owner(
          2L, new UUID(0, 3), UUID.fromString("00000000-0000-0000-0000-000000000004"));
  private static final byte[] SUBJECT = new byte[32];
  private static final int FIXED = DaemonGrantAggregator.aggregateFixedSize(ENVIRONMENT);

  @Test
  void emptyEntriesProduceNoBatches() {
    var aggregator = new DaemonGrantAggregator(FIXED + 128);

    assertTrue(aggregator.aggregateBatches(List.of(), true, ENVIRONMENT).isEmpty());
    assertTrue(aggregator.aggregateBatches(List.of(), false, ENVIRONMENT).isEmpty());
  }

  @Test
  void rejectsAggregateLimitsOutsideControlFramingRange() {
    assertThrows(IllegalArgumentException.class, () -> new DaemonGrantAggregator(0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DaemonGrantAggregator(ControlFraming.MAX_MESSAGE_BYTES + 1));
  }

  @Test
  void computesWireSizesAndVarintBoundaries() {
    assertEquals(1, DaemonGrantAggregator.varintSize(0));
    assertEquals(1, DaemonGrantAggregator.varintSize(127));
    assertEquals(2, DaemonGrantAggregator.varintSize(128));
    assertEquals(2, DaemonGrantAggregator.varintSize(16383));
    assertEquals(3, DaemonGrantAggregator.varintSize(16384));
    assertEquals(9, DaemonGrantAggregator.varintSize(Long.MAX_VALUE));

    assertEquals(9, FIXED);
    var connection = entry("", "", 0);
    assertEquals(36, DaemonGrantAggregator.encodedFieldSize(connection, false));
    assertEquals(38, DaemonGrantAggregator.encodedFieldSize(connection, true));
    var stream = entry(SUBJECT, "file", "r", 0);
    assertEquals(45, DaemonGrantAggregator.encodedFieldSize(stream, false));
    assertEquals(47, DaemonGrantAggregator.encodedFieldSize(stream, true));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void packsExactlyAtTheLimitAndSplitsOneByteShort(boolean grants) {
    var first = entry("file", "first", 0);
    var second = entry("exec", "second", 0);
    var entries = List.of(first, second);
    int exact = exactLimit(entries, grants);

    assertEquals(
        List.of(entries),
        new DaemonGrantAggregator(exact).aggregateBatches(entries, grants, ENVIRONMENT));
    assertEquals(
        List.of(List.of(first), List.of(second)),
        new DaemonGrantAggregator(exact - 1).aggregateBatches(entries, grants, ENVIRONMENT));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void splitsAcrossSubjectsWhenTheirCombinedBatchExceedsTheLimit(boolean grants) {
    byte[] otherSubject = new byte[32];
    otherSubject[0] = 1;
    var first = entry(SUBJECT, "file", "first", 0);
    var second = entry(otherSubject, "file", "second", 0);
    var entries = List.of(first, second);
    int exact = exactLimit(entries, grants);

    assertEquals(
        List.of(List.of(first), List.of(second)),
        new DaemonGrantAggregator(exact - 1).aggregateBatches(entries, grants, ENVIRONMENT));
  }

  @Test
  void keepsConnectionFirstForGrantsAndLastForRevocations() {
    var connection = entry("", "", 0);
    var first = entry("file", "first", 0);
    var second = entry("exec", "second", 0);
    var entries = List.of(first, connection, second);
    int grantLimit = exactLimit(List.of(connection, first), true);

    assertEquals(
        List.of(List.of(connection, first), List.of(second)),
        new DaemonGrantAggregator(grantLimit).aggregateBatches(entries, true, ENVIRONMENT));

    int revocationLimit = exactLimit(List.of(first, second), false);
    assertEquals(
        List.of(List.of(first, second), List.of(connection)),
        new DaemonGrantAggregator(revocationLimit).aggregateBatches(entries, false, ENVIRONMENT));
  }

  @Test
  void rejectsSingleGrantAndRevocationEntriesOverTheLimit() {
    var stream = entry("file", "r", 0);
    int grantLimit = exactLimit(List.of(stream), true);
    assertEquals(
        "single grant exceeds control message limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(grantLimit - 1)
                        .aggregateBatches(List.of(stream), true, ENVIRONMENT))
            .getMessage());
    int revokeLimit = exactLimit(List.of(stream), false);
    assertEquals(
        "single revoked grant exceeds control message limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(revokeLimit - 1)
                        .aggregateBatches(List.of(stream), false, ENVIRONMENT))
            .getMessage());

    var connection = entry("", "", 0);
    int connectionGrantLimit = exactLimit(List.of(connection), true);
    assertEquals(
        "connection grant exceeds control message limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(connectionGrantLimit - 1)
                        .aggregateBatches(List.of(connection), true, ENVIRONMENT))
            .getMessage());
    int connectionRevokeLimit = exactLimit(List.of(connection), false);
    assertEquals(
        "single revoked connection grant exceeds control limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(connectionRevokeLimit - 1)
                        .aggregateBatches(List.of(connection), false, ENVIRONMENT))
            .getMessage());
  }

  @Test
  void rejectsOversizedEntryAfterAnEarlierEntryFlushesItsBatch() {
    var small = entry("file", "small", 0);
    var oversizedStream = entry("exec", "huge", 4096);
    var connection = entry("", "huge-connection", 4096);
    int streamLimit = exactLimit(List.of(small), true);

    assertEquals(
        "single grant exceeds control message limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(streamLimit)
                        .aggregateBatches(List.of(small, oversizedStream), true, ENVIRONMENT))
            .getMessage());

    int connectionRevokeLimit = exactLimit(List.of(small), false);
    assertEquals(
        "single revoked connection grant exceeds control limit",
        assertThrows(
                IllegalArgumentException.class,
                () ->
                    new DaemonGrantAggregator(connectionRevokeLimit)
                        .aggregateBatches(List.of(small, connection), false, ENVIRONMENT))
            .getMessage());
  }

  private static int exactLimit(List<DaemonGrantRegistry.Entry> entries, boolean grants) {
    var update = GrantUpdate.newBuilder().setSequence(Long.MAX_VALUE);
    for (var entry : entries) {
      if (grants) {
        update.addGrants(entry.grant());
      } else {
        update.addRevoked(entry.grant().getKey());
      }
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.GRANT_UPDATE)
        .setEnvironmentId(ENVIRONMENT.value())
        .setGrantUpdate(update)
        .build()
        .toByteArray()
        .length;
  }

  private static DaemonGrantRegistry.Entry entry(
      String streamType, String reference, int paramBytes) {
    return entry(SUBJECT, streamType, reference, paramBytes);
  }

  private static DaemonGrantRegistry.Entry entry(
      byte[] subject, String streamType, String reference, int paramBytes) {
    GrantKey key =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(subject))
            .setStreamType(streamType)
            .setReference(reference)
            .build();
    Grant.Builder grant = Grant.newBuilder().setKey(key);
    if (paramBytes > 0) {
      grant.setParams(ByteString.copyFrom(new byte[paramBytes]));
    }
    return new DaemonGrantRegistry.Entry(ENVIRONMENT, INSTANCE, OWNER, grant.build());
  }
}
