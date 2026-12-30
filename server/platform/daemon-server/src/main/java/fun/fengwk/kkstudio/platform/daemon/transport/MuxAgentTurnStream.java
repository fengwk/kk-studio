package fun.fengwk.kkstudio.platform.daemon.transport;

import com.google.protobuf.InvalidProtocolBufferException;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** Length-prefixed AgentTurn event stream; received events are committed only by explicit ACK. */
final class MuxAgentTurnStream implements AgentTurnSubscription {
  private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;
  private static final int MAX_OPEN_BYTES = 1024;
  private static final String OPEN_TIMEOUT = "AgentTurn OPEN_ACK timed out";

  private final MuxStream stream;
  private final DataInputStream input;
  private final long runId;
  private final String streamEpoch;
  // 读写都可能阻塞在 Mux I/O 上。
  private final ReentrantLock readLock = new ReentrantLock();
  private final ReentrantLock writeLock = new ReentrantLock();
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile long receivedCursor;
  private volatile long acknowledgedCursor;

  private MuxAgentTurnStream(MuxStream stream, AgentTurnOpen open) {
    this.stream = stream;
    runId = open.getRunId();
    streamEpoch = open.getStreamEpoch();
    receivedCursor = open.getCommittedCursor();
    acknowledgedCursor = receivedCursor;
    input = new DataInputStream(new BufferedInputStream(stream.input()));
  }

  /** Opens a Studio-initiated agent-turn stream at priority 1. */
  static MuxAgentTurnStream open(
      MuxSession session, AgentTurnOpen open, ScheduledExecutorService timers) throws IOException {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(open, "open");
    if (open.getRunId() <= 0
        || open.getExecutionId() <= 0
        || open.getStreamEpoch().isBlank()
        || open.getSerializedSize() > MAX_OPEN_BYTES
        || !open.getUnknownFields().asMap().isEmpty()) {
      throw new IllegalArgumentException("AgentTurnOpen identity or size is invalid");
    }
    // Mux queues OPEN without waiting for the wire. This deadline covers that queue and OPEN_ACK.
    MuxStream stream = session.open("agent-turn", 1, open.toByteArray());
    var pending = new AtomicBoolean(true);
    try {
      var deadline =
          timers.schedule(
              () -> expireHandshake(stream, pending),
              DaemonMuxSession.CONTROL_TIMEOUT_SECONDS,
              TimeUnit.SECONDS);
      try {
        if (stream.awaitAcknowledgment().length != 0) {
          throw new IOException("AgentTurn OPEN_ACK must be empty");
        }
        // A queued timeout and a valid ACK must not both claim the stream.
        if (!pending.compareAndSet(true, false)) {
          throw new SocketTimeoutException(OPEN_TIMEOUT);
        }
      } finally {
        deadline.cancel(false);
      }
    } catch (IOException | RuntimeException error) {
      if (pending.compareAndSet(true, false)) {
        try {
          stream.reset(MuxException.CANCEL, "agent-turn handshake failed");
        } catch (IOException | RuntimeException resetFailure) {
          if (resetFailure != error) {
            error.addSuppressed(resetFailure);
          }
        }
      }
      throw error;
    }
    return new MuxAgentTurnStream(stream, open);
  }

  private static void expireHandshake(MuxStream stream, AtomicBoolean pending) {
    if (pending.compareAndSet(true, false)) {
      try {
        stream.reset(MuxException.TIMEOUT, OPEN_TIMEOUT);
      } catch (IOException ended) {
        // The Mux is already terminating; the waiter will observe that failure.
      }
    }
  }

  /** Reads and verifies the next consecutive event without acknowledging it. */
  public AgentTurnEvent readEvent() throws IOException {
    readLock.lock();
    try {
      ensureOpen();
      int length = input.readInt();
      if (length < 1 || length > MAX_MESSAGE_BYTES) {
        throw new IOException("Invalid AgentTurnEvent length");
      }
      byte[] bytes = input.readNBytes(length);
      if (bytes.length != length) {
        throw new EOFException("Truncated AgentTurnEvent");
      }
      AgentTurnEvent event;
      try {
        event = AgentTurnEvent.parseFrom(bytes);
      } catch (InvalidProtocolBufferException error) {
        throw new IOException("Invalid AgentTurnEvent protobuf", error);
      }
      if (!event.getUnknownFields().asMap().isEmpty()
          || runId != event.getRunId()
          || !streamEpoch.equals(event.getStreamEpoch())
          || receivedCursor == -1L
          || event.getCursor() != receivedCursor + 1
          || event.getBodyCase() == AgentTurnEvent.BodyCase.BODY_NOT_SET) {
        throw new IOException("AgentTurnEvent identity, cursor, or body is invalid");
      }
      ensureOpen();
      receivedCursor = event.getCursor();
      return event;
    } finally {
      readLock.unlock();
    }
  }

  /** Acknowledges an event only after the caller has durably committed it. */
  public void acknowledge(long committedCursor) throws IOException {
    writeLock.lock();
    try {
      ensureOpen();
      int ackOrder = Long.compareUnsigned(committedCursor, acknowledgedCursor);
      if (ackOrder < 0 || Long.compareUnsigned(committedCursor, receivedCursor) > 0) {
        throw new IllegalArgumentException(
            "ACK cursor must be monotonic and within received events");
      }
      AgentTurnAck ack =
          AgentTurnAck.newBuilder()
              .setRunId(runId)
              .setStreamEpoch(streamEpoch)
              .setCommittedCursor(committedCursor)
              .build();
      byte[] bytes = ack.toByteArray();
      if (bytes.length > MAX_MESSAGE_BYTES) {
        throw new IOException("AgentTurnAck is too large");
      }
      ByteArrayOutputStream framed = new ByteArrayOutputStream(Integer.BYTES + bytes.length);
      DataOutputStream output = new DataOutputStream(framed);
      output.writeInt(bytes.length);
      output.write(bytes);
      stream.output().write(framed.toByteArray());
      ensureOpen();
      acknowledgedCursor = committedCursor;
    } finally {
      writeLock.unlock();
    }
  }

  private void ensureOpen() throws IOException {
    if (closed.get()) {
      throw new IOException("AgentTurn stream is closed");
    }
  }

  @Override
  public void finish() throws IOException {
    if (closed.compareAndSet(false, true)) {
      // FIN is ordered after DATA. A reset would discard queued committed ACKs.
      stream.output().close();
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        stream.reset(MuxException.CANCEL, "AgentTurn subscription closed");
      } catch (IOException ignored) {
        // Closing is best effort after stream termination.
      }
    }
  }
}
