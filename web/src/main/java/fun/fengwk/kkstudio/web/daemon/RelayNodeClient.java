package fun.fengwk.kkstudio.web.daemon;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Origin-side API for a single authenticated node Mux relay hop. */
@Component
public final class RelayNodeClient {
  static final String TYPE = "relay";
  static final String NOT_OWNER = "relay target is not local and current";
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final int MAX_SETUP = 5376;
  // Leave room for the setup/rtc envelope around the existing operation setup limit.
  private static final int MAX_OPEN = MAX_SETUP + 32;
  private static final JsonMapper JSON =
      JsonValues.strictBuilder(JsonMapper.builder())
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
          .build();

  private final NodeMuxConnections connections;

  public RelayNodeClient(NodeMuxConnections connections) {
    this.connections = connections;
  }

  // This is node-to-node operation setup, not the source's relay OPEN or a generic carrier API.
  record Open(RelayTarget.Open setup, Boolean rtc) {
    Open {
      Objects.requireNonNull(setup);
      Objects.requireNonNull(rtc);
      Objects.requireNonNull(setup.target());
      Objects.requireNonNull(setup.ticketRef());
      Objects.requireNonNull(setup.sourceKey());
      Objects.requireNonNull(setup.operation());
    }
  }

  public MuxTransport open(ClusterOwnerRoute route, Daemon target, byte[] parameters)
      throws IOException {
    return open(route, target, parameters, false);
  }

  Hop open(ClusterOwnerRoute route, Daemon target, byte[] parameters, boolean rtc)
      throws IOException {
    if (parameters.length > MAX_SETUP) {
      throw new IOException("Relay setup exceeds limit");
    }
    Open open;
    try {
      open = new Open(JSON.readValue(parameters, RelayTarget.Open.class), rtc);
    } catch (JacksonException | NullPointerException invalid) {
      throw new IOException("Invalid relay setup");
    }
    if (!target.equals(open.setup().target())) {
      throw new IOException("Relay target mismatch");
    }
    return open(route, open);
  }

  /** Typed handoff from source admission; only an explicit pre-ACK nonowner can return null. */
  Hop open(ClusterOwnerRoute route, Open open) throws IOException {
    if (route.local()) {
      throw new IllegalArgumentException("Expected a remote relay owner");
    }
    if (JSON.writeValueAsBytes(open.setup()).length > MAX_SETUP) {
      throw new IOException("Relay setup exceeds limit");
    }
    var stream =
        connections.open(route.nodeInstanceId(), TYPE, 1, JSON.writeValueAsBytes(open), TIMEOUT);
    boolean accepted = false;
    try {
      awaitAck(stream.mux());
      var hop = new Hop(stream, open.rtc());
      accepted = true;
      return hop;
    } catch (MuxException rejected) {
      if (rejected.code() == MuxException.REFUSED_STREAM
          && NOT_OWNER.equals(rejected.getMessage())) {
        return null;
      }
      throw rejected;
    } finally {
      if (!accepted) {
        closeStream(stream);
      }
    }
  }

  private static void closeStream(NodeMuxConnections.Stream stream) {
    try {
      stream.close();
    } catch (IOException alreadyClosed) {
      // Preserve the original failure.
    }
  }

  static Open decode(byte[] parameters) throws IOException {
    if (parameters.length > MAX_OPEN) {
      throw new IOException("Relay OPEN exceeds limit");
    }
    try {
      Open open = JSON.readValue(parameters, Open.class);
      if (open != null && JSON.writeValueAsBytes(open.setup()).length <= MAX_SETUP) {
        return open;
      }
    } catch (JacksonException invalid) {
      // Metadata may contain credentials. Do not propagate parser diagnostics.
    }
    throw new IOException("Invalid relay OPEN");
  }

  static void awaitAck(MuxStream stream) throws IOException {
    FutureTask<byte[]> ack = new FutureTask<>(stream::awaitAcknowledgment);
    Thread.startVirtualThread(ack);
    try {
      if (ack.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).length != 0) {
        throw new IOException("Unexpected relay acknowledgment");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted waiting for relay acknowledgment");
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof IOException io) {
        throw io;
      }
      throw new IOException("Relay OPEN failed", failed.getCause());
    } catch (TimeoutException timeout) {
      throw new IOException("Timed out waiting for relay acknowledgment", timeout);
    } finally {
      ack.cancel(true);
    }
  }

  static final class Hop implements MuxTransport {
    private final NodeMuxConnections.Stream stream;
    private final RtcTransport rtc;
    private final AtomicReference<Consumer<String>> answer = new AtomicReference<>();
    private boolean offered;

    Hop(NodeMuxConnections.Stream stream, boolean rtc) {
      this.stream = stream;
      this.rtc =
          rtc ? new RtcTransport(stream, true, (transport, sdp) -> answer(sdp), () -> {}) : null;
    }

    synchronized void offer(String sdp, Consumer<String> reply) {
      if (rtc == null || offered) {
        return;
      }
      offered = true;
      answer.set(reply);
      rtc.sendSignal(sdp);
    }

    private void answer(String sdp) throws IOException {
      var callback = answer.getAndSet(null);
      if (callback == null) {
        throw new IOException("Unexpected RTC answer");
      }
      if (!rtc.sentData) {
        Thread.startVirtualThread(() -> callback.accept(sdp));
      }
    }

    // RelayRouter's diagnostic hook; never include metadata or SDP.
    String carrierSummary() {
      return "carrier=node-mux";
    }

    @Override
    public InputStream input() {
      return rtc == null ? stream.mux().input() : rtc.input();
    }

    @Override
    public OutputStream output() {
      return rtc == null ? stream.mux().output() : rtc.output();
    }

    @Override
    public void close() throws IOException {
      stream.close();
    }
  }

  /** On RTC-enabled hops only, bounded messages distinguish SDP from relay bytes. */
  static final class RtcTransport implements MuxTransport {
    private static final int DATA = 0;
    private static final int SIGNAL = 1;
    private static final int MAX_BODY = 16 * 1024;
    private final NodeMuxConnections.Stream stream;
    private final boolean origin;
    private final Signal incoming;
    private final Runnable dataStarted;
    private final Object writer = new Object();
    private volatile boolean receivedData;
    private volatile boolean sentData;

    @FunctionalInterface
    interface Signal {
      void receive(RtcTransport transport, String sdp) throws IOException;
    }

    RtcTransport(
        NodeMuxConnections.Stream stream, boolean origin, Signal incoming, Runnable dataStarted) {
      this.stream = stream;
      this.origin = origin;
      this.incoming = incoming;
      this.dataStarted = dataStarted;
    }

    void sendSignal(String sdp) {
      byte[] bytes = sdp.getBytes(StandardCharsets.UTF_8);
      if (bytes.length == 0 || bytes.length > MAX_BODY) {
        return;
      }
      Thread.startVirtualThread(
          () -> {
            synchronized (writer) {
              if (origin ? sentData : receivedData) {
                return;
              }
              try {
                write(SIGNAL, bytes, 0, bytes.length);
              } catch (IOException ended) {
                closeStream(stream);
              }
            }
          });
    }

    private void write(int kind, byte[] bytes, int offset, int length) throws IOException {
      byte[] record = new byte[length + 1];
      record[0] = (byte) kind;
      System.arraycopy(bytes, offset, record, 1, length);
      MuxMessages.write(stream.mux().output(), record, MAX_BODY + 1);
    }

    private final InputStream input =
        new InputStream() {
          private ByteBuffer data = ByteBuffer.allocate(0);
          private boolean signaled;

          @Override
          public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
          }

          @Override
          public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) {
              return 0;
            }
            while (!data.hasRemaining()) {
              byte[] record = MuxMessages.read(stream.mux().input(), MAX_BODY + 1);
              if (record == null) {
                return -1;
              }
              if (record.length == 1) {
                throw new IOException("Empty relay record");
              }
              if (record[0] == DATA) {
                if (!receivedData) {
                  receivedData = true;
                  dataStarted.run();
                }
                data = ByteBuffer.wrap(record, 1, record.length - 1);
              } else if (record[0] == SIGNAL && !signaled && (origin || !receivedData)) {
                signaled = true;
                incoming.receive(
                    RtcTransport.this,
                    StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(record, 1, record.length - 1))
                        .toString());
              } else {
                throw new IOException("Unexpected relay record");
              }
            }
            int count = Math.min(length, data.remaining());
            data.get(bytes, offset, count);
            return count;
          }
        };

    private final OutputStream output =
        new OutputStream() {
          @Override
          public void write(int value) throws IOException {
            write(new byte[] {(byte) value});
          }

          @Override
          public void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            synchronized (writer) {
              while (length > 0) {
                sentData = true;
                int count = Math.min(length, MAX_BODY);
                RtcTransport.this.write(DATA, bytes, offset, count);
                offset += count;
                length -= count;
              }
            }
          }
        };

    @Override
    public InputStream input() {
      return input;
    }

    @Override
    public OutputStream output() {
      return output;
    }

    @Override
    public void close() throws IOException {
      stream.close();
    }
  }
}
