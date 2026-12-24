package fun.fengwk.kkstudio.platform.daemon.server;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Splits aggregate grant updates into frames bounded by the control message limit. */
final class DaemonGrantAggregator {
  private final int aggregateMessageLimit;

  DaemonGrantAggregator(int aggregateMessageLimit) {
    if (aggregateMessageLimit < 1 || aggregateMessageLimit > ControlFraming.MAX_MESSAGE_BYTES) {
      throw new IllegalArgumentException("invalid aggregate grant update limit");
    }
    this.aggregateMessageLimit = aggregateMessageLimit;
  }

  List<List<DaemonGrantRegistry.Entry>> aggregateBatches(
      List<DaemonGrantRegistry.Entry> entries, boolean grants, EnvironmentId environmentId) {
    if (entries.isEmpty()) {
      return List.of();
    }
    return aggregateBatches(entries, grants, aggregateFixedSize(environmentId));
  }

  private List<List<DaemonGrantRegistry.Entry>> aggregateBatches(
      List<DaemonGrantRegistry.Entry> entries, boolean grants, int fixedSize) {
    Map<ByteString, List<DaemonGrantRegistry.Entry>> subjects = new LinkedHashMap<>();
    for (DaemonGrantRegistry.Entry entry : entries) {
      ByteString subjectKey = entry.grant().getKey().getSubjectKey();
      subjects.computeIfAbsent(subjectKey, ignored -> new ArrayList<>()).add(entry);
    }

    List<List<DaemonGrantRegistry.Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    for (List<DaemonGrantRegistry.Entry> subjectEntries : subjects.values()) {
      List<List<DaemonGrantRegistry.Entry>> subjectBatches =
          grants
              ? splitGrantSubject(subjectEntries, fixedSize)
              : splitRevocationSubject(subjectEntries, fixedSize);
      for (List<DaemonGrantRegistry.Entry> subjectBatch : subjectBatches) {
        if (!current.canAddAll(subjectBatch, grants, fixedSize)) {
          if (!current.entries.isEmpty()) {
            batches.add(List.copyOf(current.entries));
            current = new BatchAccumulator();
          }
          if (!current.canAddAll(subjectBatch, grants, fixedSize)) {
            throw new IllegalArgumentException(
                "single grant subject exceeds control message limit");
          }
        }
        current.addAll(subjectBatch, grants);
      }
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  private List<List<DaemonGrantRegistry.Entry>> splitGrantSubject(
      List<DaemonGrantRegistry.Entry> entries, int fixedSize) {
    DaemonGrantRegistry.Entry connection = null;
    List<DaemonGrantRegistry.Entry> streams = new ArrayList<>();
    for (DaemonGrantRegistry.Entry entry : entries) {
      if (entry.grant().getKey().getStreamType().isEmpty()) {
        connection = entry;
      } else {
        streams.add(entry);
      }
    }
    List<List<DaemonGrantRegistry.Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    if (connection != null) {
      if (!current.canAdd(connection, true, fixedSize)) {
        throw new IllegalArgumentException("connection grant exceeds control message limit");
      }
      current.add(connection, true);
    }
    for (DaemonGrantRegistry.Entry stream : streams) {
      if (!current.canAdd(stream, true, fixedSize)) {
        if (current.entries.isEmpty()) {
          throw new IllegalArgumentException("single grant exceeds control message limit");
        }
        batches.add(List.copyOf(current.entries));
        current = new BatchAccumulator();
      }
      if (!current.canAdd(stream, true, fixedSize)) {
        throw new IllegalArgumentException("single grant exceeds control message limit");
      }
      current.add(stream, true);
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  private List<List<DaemonGrantRegistry.Entry>> splitRevocationSubject(
      List<DaemonGrantRegistry.Entry> entries, int fixedSize) {
    DaemonGrantRegistry.Entry connection = null;
    List<DaemonGrantRegistry.Entry> streams = new ArrayList<>();
    for (DaemonGrantRegistry.Entry entry : entries) {
      if (entry.grant().getKey().getStreamType().isEmpty()) {
        connection = entry;
      } else {
        streams.add(entry);
      }
    }
    List<List<DaemonGrantRegistry.Entry>> batches = new ArrayList<>();
    BatchAccumulator current = new BatchAccumulator();
    for (DaemonGrantRegistry.Entry stream : streams) {
      if (!current.canAdd(stream, false, fixedSize)) {
        if (current.entries.isEmpty()) {
          throw new IllegalArgumentException("single revoked grant exceeds control message limit");
        }
        batches.add(List.copyOf(current.entries));
        current = new BatchAccumulator();
      }
      current.add(stream, false);
    }
    if (connection != null) {
      if (!current.canAdd(connection, false, fixedSize)) {
        if (!current.entries.isEmpty()) {
          batches.add(List.copyOf(current.entries));
          current = new BatchAccumulator();
        }
        if (!current.canAdd(connection, false, fixedSize)) {
          throw new IllegalArgumentException(
              "single revoked connection grant exceeds control limit");
        }
      }
      current.add(connection, false);
    }
    if (!current.entries.isEmpty()) {
      batches.add(List.copyOf(current.entries));
    }
    return batches;
  }

  static int encodedFieldSize(DaemonGrantRegistry.Entry entry, boolean grants) {
    int itemSize =
        grants ? entry.grant().getSerializedSize() : entry.grant().getKey().getSerializedSize();
    return 1 + varintSize(itemSize) + itemSize;
  }

  static int aggregateFixedSize(EnvironmentId environmentId) {
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_UPDATE)
            .setEnvironmentId(environmentId.value().toString())
            .build();
    return envelope.getSerializedSize() + varintSize((130 << 3) | 2);
  }

  static int varintSize(long value) {
    int size = 1;
    while ((value & ~0x7fL) != 0) {
      size++;
      value >>>= 7;
    }
    return size;
  }

  private boolean aggregateFits(long nestedSize, int fixedSize) {
    return fixedSize + varintSize(nestedSize) + nestedSize <= aggregateMessageLimit;
  }

  private final class BatchAccumulator {
    private final List<DaemonGrantRegistry.Entry> entries = new ArrayList<>();
    private long nestedSize = 1 + varintSize(Long.MAX_VALUE);

    private boolean canAdd(DaemonGrantRegistry.Entry entry, boolean grants, int fixedSize) {
      return aggregateFits(nestedSize + encodedFieldSize(entry, grants), fixedSize);
    }

    private boolean canAddAll(
        List<DaemonGrantRegistry.Entry> values, boolean grants, int fixedSize) {
      long candidateSize = nestedSize;
      for (DaemonGrantRegistry.Entry entry : values) {
        candidateSize += encodedFieldSize(entry, grants);
      }
      return aggregateFits(candidateSize, fixedSize);
    }

    private void add(DaemonGrantRegistry.Entry entry, boolean grants) {
      nestedSize += encodedFieldSize(entry, grants);
      entries.add(entry);
    }

    private void addAll(List<DaemonGrantRegistry.Entry> values, boolean grants) {
      values.forEach(entry -> add(entry, grants));
    }
  }
}
