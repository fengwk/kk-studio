package fun.fengwk.kkstudio.platform.orchestration.relay;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Origin-side API for one authenticated node Mux relay hop. */
public final class RelayNodeClient {
  static final String TYPE = "relay";
  static final String NOT_OWNER = "relay target is not local and current";
  static final Duration TIMEOUT = Duration.ofSeconds(10);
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

  record RelayAdmissionOpen(RelayTarget.RelayAdmission admission) {}

  Hop openAdmission(ClusterOwnerRoute route, RelayTarget.RelayAdmission admission)
      throws IOException {
    if (route.local()) {
      throw new IllegalArgumentException("Expected a remote relay owner");
    }
    byte[] parameters = JSON.writeValueAsBytes(new RelayAdmissionOpen(admission));
    if (parameters.length > 512) {
      throw new IOException("Relay admission exceeds limit");
    }
    var stream = connections.open(route.nodeInstanceId(), TYPE, 1, parameters, TIMEOUT);
    boolean accepted = false;
    try {
      awaitAck(stream.mux(), TIMEOUT);
      accepted = true;
      return new Hop(stream);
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

  static RelayAdmissionOpen decodeAdmission(byte[] parameters) throws IOException {
    if (parameters == null || parameters.length > 512) {
      throw new IOException("Relay admission exceeds limit");
    }
    try {
      RelayAdmissionOpen open = JSON.readValue(parameters, RelayAdmissionOpen.class);
      if (open == null || open.admission() == null) {
        throw new IOException("Invalid relay admission");
      }
      return open;
    } catch (JacksonException | IllegalArgumentException invalid) {
      throw new IOException("Invalid relay admission");
    }
  }

  static void awaitAck(MuxStream stream, Duration timeout) throws IOException {
    FutureTask<byte[]> ack = new FutureTask<>(stream::awaitAcknowledgment);
    Thread.startVirtualThread(ack);
    try {
      if (ack.get(timeout.toMillis(), TimeUnit.MILLISECONDS).length != 0) {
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
    } catch (TimeoutException expired) {
      throw new IOException("Timed out waiting for relay acknowledgment", expired);
    } finally {
      ack.cancel(true);
    }
  }

  static final class Hop implements MuxTransport {
    private final NodeMuxConnections.Stream stream;

    Hop(NodeMuxConnections.Stream stream) {
      this.stream = stream;
    }

    @Override
    public InputStream input() {
      return stream.mux().input();
    }

    @Override
    public OutputStream output() {
      return stream.mux().output();
    }

    void complete() {
      stream.complete();
    }

    @Override
    public void close() throws IOException {
      stream.close();
    }
  }
}
