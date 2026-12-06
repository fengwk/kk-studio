package fun.fengwk.kkstudio.web.daemon;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.websocket.server.JettyWebSocketServerContainer;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Authenticated one-hop relay ingress; it never looks up or forwards to a remote daemon. */
@Controller
public final class ClusterRelayController {
  private static final int MAX_BINARY_MESSAGE_SIZE = 16 * 1024;
  private static final long ACK_TIMEOUT_SECONDS = 10;

  private final ClusterInternalAuthentication authentication;
  private final RelayTarget destination;
  private final SystemSettingsSnapshot settings;

  public ClusterRelayController(
      ClusterInternalAuthentication authentication,
      RelayTarget destination,
      SystemSettingsSnapshot settings) {
    this.authentication = Objects.requireNonNull(authentication, "authentication");
    this.destination = Objects.requireNonNull(destination, "destination");
    this.settings = settings;
  }

  @GetMapping("/internal/relay/{environmentId}/{generation}/{instanceId}/{publicKey}")
  public void relay(
      @PathVariable String environmentId,
      @PathVariable String generation,
      @PathVariable String instanceId,
      @PathVariable String publicKey,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    try {
      authentication.verify(
          request.getMethod(),
          ClusterInternalRequests.canonicalPath(request),
          ClusterInternalRequests.authHeaders(request));
    } catch (ClusterInternalAuthenticationException.WrongTarget mismatch) {
      notOwner(response);
      return;
    }

    final RelayTickets.Daemon target;
    final byte[] parameters;
    String query = request.getQueryString();
    boolean rtc = query != null && query.endsWith(RelayNodeClient.RTC_QUERY_SUFFIX);
    try {
      target =
          new RelayTickets.Daemon(
              canonicalUuid(environmentId),
              canonicalUuid(instanceId),
              canonicalUuid(generation),
              publicKey);
      parameters =
          decodeParameters(
              rtc
                  ? query.substring(0, query.length() - RelayNodeClient.RTC_QUERY_SUFFIX.length())
                  : query);
    } catch (IllegalArgumentException invalid) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Malformed relay target or metadata");
      return;
    }

    if (!isWebSocketUpgradeRequest(request)) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "WebSocket upgrade required");
      return;
    }

    // Target admission is local-only and rechecks signed file authorization.
    RelayTarget.Opened opened = null;
    boolean upgraded = false;
    try {
      opened =
          rtc
              ? destination.open(target, parameters, settings.get().mux().stunUrls())
              : destination.open(target, parameters);
      if (opened == null) {
        notOwner(response);
        return;
      }
      awaitAcknowledgment(opened.stream());
      JettyWebSocketServerContainer container =
          JettyWebSocketServerContainer.getContainer(request.getServletContext());
      if (container == null) {
        container = JettyWebSocketServerContainer.ensureContainer(request.getServletContext());
      }
      RelayTarget.Opened acknowledged = opened;
      upgraded =
          container.upgrade(
              (upgradeRequest, upgradeResponse) -> new RelaySocket(acknowledged, destination),
              request,
              response);
      if (!upgraded && !response.isCommitted()) {
        response.sendError(HttpServletResponse.SC_BAD_REQUEST, "WebSocket upgrade failed");
      }
    } catch (IOException rejected) {
      if (!response.isCommitted()) {
        response.sendError(
            HttpServletResponse.SC_BAD_GATEWAY, "Local relay stream was not accepted");
      }
    } finally {
      if (!upgraded && opened != null) {
        RelayBridge.close(opened);
      }
    }
  }

  private static void notOwner(HttpServletResponse response) throws IOException {
    response.setHeader("X-KK-Relay-Result", "NOT_OWNER");
    response.sendError(HttpServletResponse.SC_CONFLICT, "NOT_OWNER");
  }

  private static void awaitAcknowledgment(MuxStream stream) throws IOException {
    FutureTask<byte[]> acknowledgment = new FutureTask<>(stream::awaitAcknowledgment);
    Thread.startVirtualThread(acknowledgment);
    try {
      if (acknowledgment.get(ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS).length != 0) {
        throw new IOException("Unexpected relay acknowledgement");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      acknowledgment.cancel(true);
      throw new InterruptedIOException("Interrupted waiting for local relay stream acceptance");
    } catch (ExecutionException failure) {
      throw new IOException("Local relay stream was not accepted", failure.getCause());
    } catch (TimeoutException timeout) {
      acknowledgment.cancel(true);
      throw new IOException("Timed out waiting for local relay stream acceptance", timeout);
    }
  }

  private static UUID canonicalUuid(String value) {
    UUID parsed = UUID.fromString(value);
    if (!parsed.toString().equals(value)) {
      throw new IllegalArgumentException("Non-canonical UUID");
    }
    return parsed;
  }

  private static byte[] decodeParameters(String rawQuery) {
    if (rawQuery == null || !rawQuery.startsWith("metadata=") || rawQuery.indexOf('&') >= 0) {
      throw new IllegalArgumentException("Malformed relay metadata query");
    }
    String encoded = rawQuery.substring("metadata=".length());
    byte[] decoded = Base64.getUrlDecoder().decode(encoded);
    if (decoded.length > RelayNodeClient.MAX_PARAMETERS
        || !RelayTickets.encode(decoded).equals(encoded)) {
      throw new IllegalArgumentException("Invalid relay metadata");
    }
    return decoded;
  }

  private static boolean isWebSocketUpgradeRequest(HttpServletRequest request) {
    String upgrade = request.getHeader("Upgrade");
    String connection = request.getHeader("Connection");
    return "websocket".equalsIgnoreCase(upgrade)
        && connection != null
        && Arrays.stream(connection.split(","))
            .map(String::trim)
            .anyMatch("upgrade"::equalsIgnoreCase);
  }

  /** One admitted lease: optional SDP in text frames, untouched relay bytes in binary frames. */
  public static final class RelaySocket implements Session.Listener {
    private final RelayTarget.Opened stream;
    private final RelayTarget destination;
    private final Object writeLock = new Object();
    private boolean offered;
    private boolean binaryStarted;
    private Session socket;
    private ByteBuffer pending;
    private boolean closed;
    private CompletableFuture<Void> writing;

    RelaySocket(RelayTarget.Opened stream, RelayTarget destination) {
      this.stream = stream;
      this.destination = destination;
    }

    @Override
    public void onWebSocketOpen(Session session) {
      socket = session;
      session.setMaxBinaryMessageSize(MAX_BINARY_MESSAGE_SIZE);
      session.setMaxTextMessageSize(RelayNodeClient.MAX_SDP_BYTES);
      session.demand();
      Thread.startVirtualThread(() -> RelayBridge.run(stream, new SocketTransport()));
    }

    @Override
    public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
      boolean accepted;
      boolean hasPayload = payload.hasRemaining();
      synchronized (this) {
        accepted = !closed && pending == null;
        if (accepted && hasPayload) {
          if (!binaryStarted) {
            binaryStarted = true;
            destination.cancelRtc(stream.rtcAdmission());
          }
          pending = ByteBuffer.allocate(payload.remaining());
          pending.put(payload.duplicate()).flip();
        }
      }
      if (!accepted) {
        callback.fail(new IOException("Relay receive buffer is full"));
        closeSocket(1009, "Relay receive buffer full");
        return;
      }
      callback.succeed();
      synchronized (this) {
        if (hasPayload) {
          notifyAll();
        } else if (!closed) {
          socket.demand();
        }
      }
    }

    @Override
    public void onWebSocketText(String message) {
      synchronized (this) {
        var admission = stream.rtcAdmission();
        if (!closed
            && !binaryStarted
            && !offered
            && admission != null
            && !message.isEmpty()
            && message.getBytes(StandardCharsets.UTF_8).length <= RelayNodeClient.MAX_SDP_BYTES) {
          offered = true;
          destination.offerRtc(
              admission, message, answer -> Thread.startVirtualThread(() -> sendAnswer(answer)));
          socket.demand();
          return;
        }
      }
      closeSocket(1003, "Unexpected relay text frame");
    }

    private void sendAnswer(String answer) {
      synchronized (writeLock) {
        synchronized (this) {
          if (closed || binaryStarted) {
            return;
          }
        }
        try {
          send(callback -> socket.sendText(answer, callback));
        } catch (IOException failure) {
          closeSocket(1011, "Relay signaling write failed");
        }
      }
    }

    @Override
    public void onWebSocketError(Throwable cause) {
      closeSocket(1011, "Relay WebSocket error");
    }

    @Override
    public void onWebSocketClose(int statusCode, String reason, Callback callback) {
      synchronized (this) {
        closed = true;
        destination.cancelRtc(stream.rtcAdmission());
        notifyAll();
        if (writing != null) {
          writing.completeExceptionally(new IOException("Relay WebSocket closed"));
        }
      }
      callback.succeed();
    }

    private InputStream input() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          byte[] one = new byte[1];
          return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          synchronized (RelaySocket.this) {
            if (length == 0) {
              return 0;
            }
            while (pending == null && !closed) {
              try {
                RelaySocket.this.wait();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted waiting for relay bytes");
              }
            }
            if (pending == null) {
              return -1;
            }
            int count = Math.min(length, pending.remaining());
            pending.get(bytes, offset, count);
            if (!pending.hasRemaining()) {
              pending = null;
              if (!closed) {
                socket.demand();
              }
            }
            return count;
          }
        }
      };
    }

    private OutputStream output() {
      return new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          byte[] one = {(byte) value};
          write(one, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          if (length == 0) {
            return;
          }
          synchronized (writeLock) {
            send(callback -> socket.sendBinary(ByteBuffer.wrap(bytes, offset, length), callback));
          }
        }
      };
    }

    private void send(Consumer<Callback> write) throws IOException {
      CompletableFuture<Void> sent = new CompletableFuture<>();
      synchronized (this) {
        if (closed) {
          throw new IOException("Relay WebSocket closed");
        }
        writing = sent;
      }
      try {
        write.accept(Callback.from(() -> sent.complete(null), sent::completeExceptionally));
        sent.get(10, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("Interrupted sending relay bytes");
      } catch (ExecutionException | TimeoutException failure) {
        throw new IOException("Relay WebSocket write failed", failure);
      } finally {
        synchronized (RelaySocket.this) {
          writing = null;
        }
      }
    }

    private void closeSocket(int status, String reason) {
      Session current;
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
        destination.cancelRtc(stream.rtcAdmission());
        pending = null;
        notifyAll();
        if (writing != null) {
          writing.completeExceptionally(new IOException("Relay WebSocket closed"));
        }
        current = socket;
      }
      if (current != null) {
        current.close(status, reason, Callback.NOOP);
      }
    }

    private final class SocketTransport implements MuxTransport {
      @Override
      public InputStream input() {
        return RelaySocket.this.input();
      }

      @Override
      public OutputStream output() {
        return RelaySocket.this.output();
      }

      @Override
      public void close() {
        closeSocket(1000, "Relay stream ended");
      }
    }
  }
}
