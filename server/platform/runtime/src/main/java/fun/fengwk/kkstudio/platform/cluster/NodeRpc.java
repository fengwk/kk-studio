package fun.fengwk.kkstudio.platform.cluster;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxStream;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One typed request and one reply per authenticated node stream. No implicit retries. */
@Component
public final class NodeRpc implements AutoCloseable {
  public static final String REQUEST_TOO_LARGE = "rpc.request-too-large";
  public static final String RESPONSE_TOO_LARGE = "rpc.response-too-large";
  public static final String INVALID_RESPONSE = "rpc.invalid-response";

  private static final byte[] ACK = {};
  private static final int ERROR_LIMIT = 4096;
  private static final int MAX_PROCEDURE_BYTES = 64;
  private static final Duration INCOMING_LIMIT = Duration.ofSeconds(35);

  private final NodeMuxConnections connections;
  private final ObjectMapper mapper;
  private final Map<String, Registered> handlers = new ConcurrentHashMap<>();
  private final ScheduledThreadPoolExecutor timer =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("node-rpc-deadline").factory());

  public NodeRpc(NodeMuxConnections connections, ObjectMapper mapper) {
    this.connections = connections;
    this.mapper = mapper;
    timer.setRemoveOnCancelPolicy(true);
    connections.register("rpc", this::dispatch);
  }

  public record Procedure<Q, R>(
      String name,
      Class<Q> request,
      Class<R> response,
      int maxRequestBytes,
      int maxResponseBytes,
      Duration incomingTimeout) {
    public Procedure(
        String name,
        Class<Q> request,
        Class<R> response,
        int maxRequestBytes,
        int maxResponseBytes) {
      this(name, request, response, maxRequestBytes, maxResponseBytes, INCOMING_LIMIT);
    }

    public Procedure {
      if (!name.matches("[a-z][a-z0-9.-]{0," + (MAX_PROCEDURE_BYTES - 1) + "}")
          || maxRequestBytes <= 0
          || maxResponseBytes <= 0
          || maxResponseBytes == Integer.MAX_VALUE) {
        throw new IllegalArgumentException("Invalid node RPC procedure");
      }
      Objects.requireNonNull(request);
      Objects.requireNonNull(response);
      Objects.requireNonNull(incomingTimeout);
      if (incomingTimeout.isZero() || incomingTimeout.isNegative()) {
        throw new IllegalArgumentException("Invalid node RPC incoming timeout");
      }
    }
  }

  @FunctionalInterface
  public interface Handler<Q, R> {
    R handle(UUID peer, Q request) throws IOException;
  }

  public static final class Failure extends IOException {
    private final String code;

    public Failure(String code, String message) {
      super(message);
      this.code = Objects.requireNonNull(code);
    }

    public String code() {
      return code;
    }
  }

  public static final class Unavailable extends IOException {
    private final boolean admitted;

    public Unavailable(boolean admitted, IOException cause) {
      super("Node RPC unavailable", cause);
      this.admitted = admitted;
    }

    /** True once the peer accepted the stream and the request could have been sent. */
    public boolean admitted() {
      return admitted;
    }
  }

  private record ErrorReply(String code, String message) {}

  @FunctionalInterface
  private interface StreamHandler {
    void handle(UUID peer, NodeMuxConnections.Stream lease) throws IOException;
  }

  private record Registered(Duration incomingTimeout, StreamHandler handler) {}

  public <Q, R> void register(Procedure<Q, R> procedure, Handler<Q, R> handler) {
    if (handlers.putIfAbsent(
            procedure.name(),
            new Registered(
                procedure.incomingTimeout(),
                (peer, lease) -> serve(procedure, handler, peer, lease)))
        != null) {
      throw new IllegalStateException("Duplicate node RPC procedure: " + procedure.name());
    }
  }

  public <Q, R> R call(UUID target, Procedure<Q, R> procedure, Q request, Duration timeout)
      throws IOException {
    long start = System.nanoTime();
    long budget = timeout.toNanos();
    boolean admitted = false;
    try {
      byte[] body = encode(request, procedure.maxRequestBytes(), REQUEST_TOO_LARGE);
      try (var lease =
          connections.open(
              target,
              "rpc",
              1,
              procedure.name().getBytes(StandardCharsets.US_ASCII),
              remaining(start, budget))) {
        MuxStream stream = lease.mux();
        ScheduledFuture<?> deadline = expire(stream, remaining(start, budget));
        try {
          if (stream.awaitAcknowledgment().length != 0) {
            throw new IOException("Invalid node RPC acknowledgment");
          }
          admitted = true;
          MuxMessages.write(stream.output(), body, procedure.maxRequestBytes());
          stream.output().close();
          byte[] reply =
              packet(stream.input(), Math.max(procedure.maxResponseBytes(), ERROR_LIMIT) + 1);
          int size = reply.length - 1;
          remaining(start, budget);
          if (reply[0] == 0) {
            lease.complete();
            if (size > procedure.maxResponseBytes()) {
              throw new Failure(RESPONSE_TOO_LARGE, "Node RPC response exceeds its limit");
            }
            try {
              R result = decode(reply, 1, procedure.response());
              remaining(start, budget);
              return result;
            } catch (SocketTimeoutException timeoutFailure) {
              throw timeoutFailure;
            } catch (IOException invalid) {
              throw new Failure(INVALID_RESPONSE, "Invalid node RPC response");
            }
          }
          if (reply[0] == 1 && size <= ERROR_LIMIT) {
            ErrorReply error = decode(reply, 1, ErrorReply.class);
            if (error.code() != null && !error.code().isBlank()) {
              lease.complete();
              throw new Failure(error.code(), error.message());
            }
          }
          throw new IOException("Invalid node RPC reply");
        } finally {
          deadline.cancel(false);
        }
      }
    } catch (Failure failure) {
      throw failure;
    } catch (IOException failure) {
      throw new Unavailable(admitted, failure);
    }
  }

  private void dispatch(UUID peer, NodeMuxConnections.Stream lease) throws IOException {
    MuxStream stream = lease.mux();
    byte[] parameters = stream.parameters();
    var handler =
        parameters.length > MAX_PROCEDURE_BYTES
            ? null
            : handlers.get(new String(parameters, StandardCharsets.US_ASCII));
    if (handler == null) {
      stream.reset(MuxException.REFUSED_STREAM, "Unknown node RPC procedure");
      return;
    }
    ScheduledFuture<?> deadline = expire(stream, handler.incomingTimeout());
    try {
      handler.handler().handle(peer, lease);
    } finally {
      deadline.cancel(false);
    }
  }

  private <Q, R> void serve(
      Procedure<Q, R> procedure, Handler<Q, R> handler, UUID peer, NodeMuxConnections.Stream lease)
      throws IOException {
    MuxStream stream = lease.mux();
    stream.acknowledge(ACK);
    Q request = decode(packet(stream.input(), procedure.maxRequestBytes()), 0, procedure.request());
    byte kind = 0;
    byte[] body;
    try {
      body =
          encode(handler.handle(peer, request), procedure.maxResponseBytes(), RESPONSE_TOO_LARGE);
    } catch (Failure failure) {
      kind = 1;
      body =
          encode(
              new ErrorReply(failure.code(), abbreviate(failure.getMessage())),
              ERROR_LIMIT,
              RESPONSE_TOO_LARGE);
    }
    byte[] reply = new byte[body.length + 1];
    reply[0] = kind;
    System.arraycopy(body, 0, reply, 1, body.length);
    MuxMessages.write(stream.output(), reply, reply.length);
    stream.output().close();
    lease.complete();
  }

  private static String abbreviate(String message) {
    return message == null || message.length() <= 500 ? message : message.substring(0, 500);
  }

  private static byte[] packet(InputStream input, int maxBytes) throws IOException {
    byte[] body = MuxMessages.read(input, maxBytes);
    if (body == null || input.read() != -1) {
      throw new IOException("Expected exactly one node RPC packet");
    }
    return body;
  }

  private byte[] encode(Object value, int maxBytes, String sizeError) throws IOException {
    try {
      byte[] bytes = mapper.writeValueAsBytes(Objects.requireNonNull(value));
      if (bytes.length > maxBytes) {
        throw new Failure(sizeError, "Node RPC packet exceeds its procedure limit");
      }
      return bytes;
    } catch (JacksonException failure) {
      throw new IOException("Could not encode node RPC packet", failure);
    }
  }

  private <T> T decode(byte[] bytes, int offset, Class<T> type) throws IOException {
    try {
      T value =
          mapper
              .readerFor(type)
              .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .readValue(Arrays.copyOfRange(bytes, offset, bytes.length));
      if (value != null) {
        return value;
      }
      throw new IOException("Null node RPC packet");
    } catch (JacksonException failure) {
      throw new IOException("Invalid node RPC packet", failure);
    }
  }

  private ScheduledFuture<?> expire(MuxStream stream, Duration timeout) {
    return timer.schedule(
        () -> {
          stream.reset(MuxException.TIMEOUT, "Node RPC deadline exceeded");
          return null;
        },
        timeout.toNanos(),
        TimeUnit.NANOSECONDS);
  }

  private static Duration remaining(long start, long budget) throws SocketTimeoutException {
    long nanos = budget - (System.nanoTime() - start);
    if (nanos <= 0) {
      throw new SocketTimeoutException("Node RPC deadline exceeded");
    }
    return Duration.ofNanos(nanos);
  }

  @PreDestroy
  @Override
  public void close() {
    timer.shutdownNow();
  }
}
