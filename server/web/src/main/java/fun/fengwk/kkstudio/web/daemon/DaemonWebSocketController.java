package fun.fengwk.kkstudio.web.daemon;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.websocket.server.JettyWebSocketServerContainer;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSessions;
import fun.fengwk.kkstudio.platform.daemon.transport.DaemonMuxSession;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Noise/Mux daemon endpoint. The query identity is only an untrusted route-generation hint. */
@Controller
public final class DaemonWebSocketController {
  public static final String PATH = "/ws/daemon";
  private static final Logger log = LoggerFactory.getLogger(DaemonWebSocketController.class);
  private static final int MAX_BINARY_MESSAGE_SIZE = 1024 * 1024;

  private final StudioNoiseKeys noiseKeys;
  private final DaemonSessions sessions;
  private final ScheduledExecutorService timers;
  private final RelayConnections relays;
  private final RelayRouter relayService;

  public DaemonWebSocketController(
      StudioNoiseKeys noiseKeys,
      DaemonSessions sessions,
      @Qualifier("daemonControlTimers") ScheduledExecutorService timers,
      RelayConnections relays,
      RelayRouter relayService) {
    this.noiseKeys = Objects.requireNonNull(noiseKeys, "noiseKeys");
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.timers = Objects.requireNonNull(timers, "timers");
    this.relays = relays;
    this.relayService = relayService;
  }

  @GetMapping(PATH)
  public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
    if (!isWebSocketUpgradeRequest(request)) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "WebSocket upgrade required");
      return;
    }

    String[] values = request.getParameterValues("environmentId");
    if (values == null || values.length != 1) {
      response.sendError(
          HttpServletResponse.SC_BAD_REQUEST, "A single canonical environmentId is required");
      return;
    }

    final EnvironmentId hint;
    try {
      hint = EnvironmentId.parse(values[0]);
    } catch (IllegalArgumentException error) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Malformed environmentId");
      return;
    }

    JettyWebSocketServerContainer container =
        JettyWebSocketServerContainer.getContainer(request.getServletContext());
    if (container == null) {
      container = JettyWebSocketServerContainer.ensureContainer(request.getServletContext());
    }
    container.setMaxBinaryMessageSize(MAX_BINARY_MESSAGE_SIZE);
    boolean upgraded =
        container.upgrade(
            (upgradeRequest, upgradeResponse) ->
                new DaemonSocket(hint, noiseKeys, sessions, timers, relays, relayService),
            request,
            response);
    if (!upgraded && !response.isCommitted()) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "WebSocket upgrade required");
    }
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

  /** Jetty requires a public listener class for callback method handles. */
  public static final class DaemonSocket implements Session.Listener, MuxTransport {
    private final EnvironmentId hint;
    private final StudioNoiseKeys noiseKeys;
    private final DaemonSessions sessions;
    private final ScheduledExecutorService timers;
    private final RelayConnections relays;
    private final RelayRouter router;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition dataAvailable = lock.newCondition();

    private Session socket;
    private ByteBuffer pending;
    private boolean closed;
    private CompletableFuture<Void> write;

    DaemonSocket(
        EnvironmentId hint,
        StudioNoiseKeys noiseKeys,
        DaemonSessions sessions,
        ScheduledExecutorService timers,
        RelayConnections relays,
        RelayRouter router) {
      this.hint = hint;
      this.noiseKeys = noiseKeys;
      this.sessions = sessions;
      this.timers = timers;
      this.relays = relays;
      this.router = router;
    }

    @Override
    public void onWebSocketOpen(Session session) {
      socket = session;
      session.setMaxBinaryMessageSize(MAX_BINARY_MESSAGE_SIZE);
      // DaemonMuxSession owns Mux ping/read-idle liveness; disable Jetty's default idle timeout.
      session.setIdleTimeout(Duration.ZERO);
      session.demand();
      Thread.startVirtualThread(
          () -> {
            try {
              DaemonMuxSession.run(
                  this,
                  noiseKeys.privateKey(),
                  sessions,
                  hint,
                  timers,
                  relays,
                  router::serveDaemon,
                  router::registerTemp,
                  router::signalP2p,
                  noiseKeys.deploymentId());
            } catch (Exception error) {
              log.debug("daemon Mux session ended: {}", error.toString());
              closeSocket(1011, "daemon session failed");
            }
          });
    }

    @Override
    public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
      boolean hasPayload = payload.hasRemaining();
      boolean accepted;
      lock.lock();
      try {
        accepted = !closed && pending == null;
        if (accepted && hasPayload) {
          pending = ByteBuffer.allocate(payload.remaining());
          pending.put(payload.duplicate()).flip();
        }
      } finally {
        lock.unlock();
      }
      if (accepted) {
        callback.succeed();
        lock.lock();
        try {
          if (hasPayload) {
            dataAvailable.signalAll();
          } else if (!closed) {
            socket.demand();
          }
        } finally {
          lock.unlock();
        }
      } else {
        callback.fail(new IOException("Only one inbound WebSocket chunk may be pending"));
        closeSocket(1009, "inbound chunk already pending");
      }
    }

    @Override
    public void onWebSocketText(String message) {
      closeSocket(1003, "binary frames required");
    }

    @Override
    public void onWebSocketError(Throwable cause) {
      closeSocket(1011, "WebSocket error");
    }

    @Override
    public void onWebSocketClose(int statusCode, String reason, Callback callback) {
      lock.lock();
      try {
        closed = true;
        dataAvailable.signalAll();
        if (write != null) {
          write.completeExceptionally(new IOException("WebSocket closed"));
        }
      } finally {
        lock.unlock();
      }
      callback.succeed();
    }

    @Override
    public InputStream input() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          byte[] one = new byte[1];
          return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          lock.lock();
          try {
            if (length == 0) {
              return 0;
            }
            while (pending == null && !closed) {
              try {
                dataAvailable.await();
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted waiting for WebSocket data");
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
          } finally {
            lock.unlock();
          }
        }
      };
    }

    @Override
    public OutputStream output() {
      return new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          throw new IOException("Mux writes complete records only");
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          CompletableFuture<Void> sent = new CompletableFuture<>();
          lock.lock();
          try {
            if (closed) {
              throw new IOException("WebSocket closed");
            }
            write = sent;
          } finally {
            lock.unlock();
          }
          try {
            socket.sendBinary(
                ByteBuffer.wrap(bytes, offset, length),
                Callback.from(() -> sent.complete(null), sent::completeExceptionally));
            sent.get();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted sending WebSocket data");
          } catch (ExecutionException error) {
            throw new IOException("WebSocket send failed", error.getCause());
          } finally {
            lock.lock();
            try {
              write = null;
            } finally {
              lock.unlock();
            }
          }
        }
      };
    }

    @Override
    public void close() {
      closeSocket(1000, "daemon session ended");
    }

    private void closeSocket(int status, String reason) {
      Session current;
      lock.lock();
      try {
        if (closed) {
          return;
        }
        closed = true;
        pending = null;
        dataAvailable.signalAll();
        if (write != null) {
          write.completeExceptionally(new IOException("WebSocket closed"));
        }
        current = socket;
      } finally {
        lock.unlock();
      }
      if (current != null) {
        current.close(status, reason, Callback.NOOP);
      }
    }
  }
}
