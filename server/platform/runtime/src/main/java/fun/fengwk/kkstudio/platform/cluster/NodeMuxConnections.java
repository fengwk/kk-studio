package fun.fengwk.kkstudio.platform.cluster;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** Owns the reusable WSS Mux session and application stream leases for each live peer. */
@Slf4j
@Component
public final class NodeMuxConnections implements AutoCloseable {
  public static final String PATH = "/ws/cluster";
  private static final String SOURCE = PATH + "?source=";
  private static final Duration HANDSHAKE = Duration.ofSeconds(5);
  private static final Set<String> TYPES = Set.of("relay", "ide-http", "rpc");

  private final UUID local;
  private final String releaseVersion;
  private final ClusterNodeRegistry registry;
  private final ClusterInternalAuthentication auth;
  private final HttpClient http;
  private final Duration idle;
  private final Map<UUID, Pair> pairs = new HashMap<>();
  private final Map<String, Incoming> handlers = new HashMap<>();
  private final ReentrantLock lock = new ReentrantLock();
  private final ScheduledThreadPoolExecutor timers =
      new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("cluster-mux-timer").factory());
  private boolean closed;

  @Autowired
  public NodeMuxConnections(
      @Qualifier("nodeInstanceId") UUID local,
      ClusterNodeRegistry registry,
      ClusterInternalAuthentication auth,
      @Qualifier("clusterInternalHttpClient") HttpClient http) {
    this(local, loadReleaseVersion(), registry, auth, http, Duration.ofSeconds(60));
  }

  private static String loadReleaseVersion() {
    try (var resource = NodeMuxConnections.class.getResourceAsStream("release-version.txt")) {
      if (resource != null) {
        String version = new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
        if (!version.isEmpty() && !version.equals("${project.version}")) {
          return version;
        }
      }
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read Studio release version", e);
    }
    throw new IllegalStateException("Missing generated Studio release version");
  }

  // Mutable pair state is protected by the instance ReentrantLock. Never wait for I/O under it.
  private static final class Pair {
    final UUID peer;
    final URI origin;
    final CompletableFuture<MuxSession> ready = new CompletableFuture<>();
    boolean inbound;
    boolean draining;
    int streams;
    MuxSession session;
    CompletableFuture<WebSocket> dial;
    ScheduledFuture<?> timer;
    Object idleEpoch;

    Pair(UUID peer, URI origin) {
      this.peer = peer;
      this.origin = origin;
    }
  }

  public NodeMuxConnections(
      UUID local,
      String releaseVersion,
      ClusterNodeRegistry registry,
      ClusterInternalAuthentication auth,
      HttpClient http,
      Duration idle) {
    this.local = local;
    this.releaseVersion =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(releaseVersion.getBytes(StandardCharsets.UTF_8));
    this.registry = registry;
    this.auth = auth;
    this.http = http;
    if (idle.isZero() || idle.isNegative()) {
      throw new IllegalArgumentException("Idle interval must be positive");
    }
    this.idle = idle;
    timers.setRemoveOnCancelPolicy(true);
  }

  /**
   * Called on a virtual thread; acknowledge only after accepting the request and its parameters.
   */
  @FunctionalInterface
  public interface Incoming {
    void handle(UUID peer, Stream stream) throws IOException;
  }

  public void register(String type, Incoming handler) {
    requireType(type);
    lock.lock();
    try {
      if (closed || handlers.putIfAbsent(type, Objects.requireNonNull(handler)) != null) {
        throw new IllegalStateException("Cluster stream handler unavailable: " + type);
      }
    } finally {
      lock.unlock();
    }
  }

  /** Scope an application stream. Close cancels unless complete() has released it gracefully. */
  public final class Stream implements AutoCloseable {
    private final Pair pair;
    private final MuxStream mux;
    private final AtomicBoolean released = new AtomicBoolean();

    private Stream(Pair pair, MuxStream mux) {
      this.pair = pair;
      this.mux = mux;
    }

    public MuxStream mux() {
      return mux;
    }

    /** Release after closing output and consuming input through EOF. Does not reset the stream. */
    public void complete() {
      if (released.compareAndSet(false, true)) {
        release(pair);
      }
    }

    @Override
    public void close() throws IOException {
      if (released.compareAndSet(false, true)) {
        try {
          mux.close();
        } finally {
          release(pair);
        }
      }
    }
  }

  /**
   * Acquire the shared carrier and queue one OPEN within the given time budget. The caller owns the
   * returned stream and applies its own ACK and I/O deadlines. This call never resends OPEN.
   */
  public Stream open(UUID peer, String type, int priority, byte[] parameters, Duration timeout)
      throws IOException {
    requireType(type);
    long budget = timeout.toNanos();
    long start = System.nanoTime();
    if (budget <= 0) {
      throw new IllegalArgumentException("Open timeout must be positive");
    }
    URI origin = lookupPeer(peer, start, budget);
    Pair pair;
    lock.lock();
    try {
      if (closed) {
        throw new IOException("Cluster Mux is closed");
      }
      if (System.nanoTime() - start >= budget) {
        throw new IOException("Cluster Mux open timed out");
      }
      pair = pairs.get(peer);
      if (pair == null) {
        pair = reserve(peer, origin);
        Pair pending = pair;
        Thread.startVirtualThread(() -> dial(pending));
      } else if (!origin.equals(pair.origin) || pair.draining) {
        throw new IOException("Cluster Mux connection is draining or its origin changed");
      }
      retain(pair);
    } finally {
      lock.unlock();
    }
    boolean opened = false;
    try {
      MuxSession session =
          pair.ready.get(Math.max(0, budget - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
      lock.lock();
      try {
        if (closed || pairs.get(peer) != pair || System.nanoTime() - start >= budget) {
          throw new IOException("Cluster Mux connection expired before OPEN");
        }
        Stream stream = new Stream(pair, session.open(type, priority, parameters));
        opened = true;
        return stream;
      } finally {
        lock.unlock();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted waiting for cluster Mux");
    } catch (ExecutionException | TimeoutException e) {
      throw new IOException("Could not acquire cluster Mux connection", e);
    } finally {
      if (!opened) {
        release(pair);
      }
    }
  }

  private URI lookupPeer(UUID peer, long start, long budget) throws IOException {
    FutureTask<URI> lookup = new FutureTask<>(() -> livePeer(peer));
    Thread.startVirtualThread(lookup);
    try {
      return lookup.get(Math.max(0, budget - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted looking up cluster peer");
    } catch (TimeoutException e) {
      throw new IOException("Cluster peer lookup timed out", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof IOException failure) {
        throw failure;
      }
      throw new IOException("Cluster peer lookup failed", e.getCause());
    } finally {
      lookup.cancel(true);
    }
  }

  /** Authenticates the exact secure upgrade request and reserves the sole incoming carrier. */
  public Admission admit(String host, int port, String requestPath, Map<String, String> headers)
      throws IOException {
    UUID peer;
    try {
      if (releaseVersion.isEmpty() || !requestPath.startsWith(SOURCE)) {
        throw new IllegalArgumentException();
      }
      peer = UUID.fromString(requestPath.substring(SOURCE.length(), SOURCE.length() + 36));
    } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
      throw new IOException("Invalid cluster Mux request", e);
    }
    if (!path(peer).equals(requestPath)) {
      throw new IOException("Cluster Mux request path or release version mismatch");
    }
    auth.verify("GET", requestPath, headers);
    URI localOrigin = liveOrigin(local);
    int expectedPort = localOrigin.getPort() == -1 ? 443 : localOrigin.getPort();
    if (!localOrigin.getHost().equalsIgnoreCase(host) || expectedPort != port) {
      throw new IOException("Cluster Mux request authority does not match the local registration");
    }
    URI origin = distinctPeerOrigin(peer);
    lock.lock();
    try {
      if (closed) {
        throw new IOException("Cluster Mux is closed");
      }
      Pair pair = pairs.get(peer);
      if (pair == null) {
        pair = reserve(peer, origin);
      } else if (!origin.equals(pair.origin)
          || pair.inbound
          || pair.session != null
          || UuidOrder.compare(local, peer) < 0) {
        // A published carrier always wins. If both upgrades are in flight, smaller UUID dials.
        return null;
      }
      pair.inbound = true;
      return new Admission(pair);
    } finally {
      lock.unlock();
    }
  }

  /** Single-use reservation, expiring if Jetty never opens the socket. */
  public final class Admission {
    private final Pair pair;

    private Admission(Pair pair) {
      this.pair = pair;
    }

    public void attach(ClusterMuxCarrier carrier) {
      connected(pair, carrier, true);
    }
  }

  private String path(UUID source) {
    return SOURCE + source + "&version=" + releaseVersion;
  }

  private URI livePeer(UUID peer) throws IOException {
    liveOrigin(local);
    return distinctPeerOrigin(peer);
  }

  private URI distinctPeerOrigin(UUID peer) throws IOException {
    if (releaseVersion.isEmpty() || local.equals(peer)) {
      throw new IOException("Cluster Mux requires a release version and a distinct peer");
    }
    return liveOrigin(peer);
  }

  private URI liveOrigin(UUID node) throws IOException {
    return registry
        .liveInternalOrigin(node)
        .filter(
            uri ->
                "https".equals(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getRawPath().isEmpty()
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null)
        .orElseThrow(() -> new IOException("No live TLS origin for cluster node " + node));
  }

  private Pair reserve(UUID peer, URI origin) {
    Pair pair = new Pair(peer, origin);
    pairs.put(peer, pair);
    pair.timer =
        timers.schedule(
            () -> failed(pair, new IOException("Cluster Mux upgrade timed out"), true),
            HANDSHAKE.toNanos(),
            TimeUnit.NANOSECONDS);
    return pair;
  }

  private void dial(Pair pair) {
    try {
      String path = path(local);
      var builder = http.newWebSocketBuilder().connectTimeout(HANDSHAKE);
      auth.sign("GET", path, pair.peer).forEach(builder::header);
      var listener = new ClusterMuxCarrier.Client(carrier -> connected(pair, carrier, false));
      var attempt =
          builder.buildAsync(URI.create("wss://" + pair.origin.getRawAuthority() + path), listener);
      lock.lock();
      try {
        if (pairs.get(pair.peer) != pair) {
          attempt.cancel(true);
        } else {
          pair.dial = attempt;
        }
      } finally {
        lock.unlock();
      }
      attempt.whenComplete(
          (socket, error) -> {
            if (error != null) {
              Throwable cause = error.getCause() == null ? error : error.getCause();
              if (!(cause instanceof WebSocketHandshakeException rejection)
                  || rejection.getResponse().statusCode() != 409) {
                failed(pair, error, false);
              }
              // A 409 can precede the winning incoming upgrade. The reservation remains
              // bounded.
            }
          });
    } catch (RuntimeException e) {
      failed(pair, e, false);
    }
  }

  private void failed(Pair pair, Throwable error, boolean expired) {
    lock.lock();
    try {
      if (!closed
          && pair.session == null
          && (expired || !pair.inbound)
          && pairs.remove(pair.peer, pair)) {
        pair.timer.cancel(false);
        pair.ready.completeExceptionally(error);
        if (pair.dial != null) {
          pair.dial.cancel(true);
        }
      }
    } finally {
      lock.unlock();
    }
  }

  private void connected(Pair pair, ClusterMuxCarrier carrier, boolean inbound) {
    lock.lock();
    try {
      if (closed
          || pairs.get(pair.peer) != pair
          || pair.session != null
          || pair.inbound != inbound) {
        carrier.close();
        return;
      }
      pair.timer.cancel(false);
      pair.timer = null;
      MuxSession session = MuxSession.plaintext(carrier, !inbound);
      pair.session = session;
      pair.ready.complete(session);
      armIdle(pair);
      Thread.startVirtualThread(() -> accept(pair, session, carrier));
    } finally {
      lock.unlock();
    }
  }

  private void accept(Pair pair, MuxSession session, ClusterMuxCarrier carrier) {
    try {
      while (true) {
        MuxStream mux = session.accept();
        lock.lock();
        try {
          if (pairs.get(pair.peer) != pair || pair.draining) {
            mux.reset(MuxException.REFUSED_STREAM, "Cluster Mux draining");
            continue;
          }
          retain(pair);
        } finally {
          lock.unlock();
        }
        Stream stream = new Stream(pair, mux);
        Thread.startVirtualThread(() -> deliver(pair, stream));
      }
    } catch (IOException ended) {
      lock.lock();
      try {
        if (!pair.draining) {
          pair.draining = true;
          session.close();
        }
      } finally {
        lock.unlock();
      }
      // GOAWAY stops accept() before the writer has flushed and drained the session.
      carrier.awaitTermination();
      lock.lock();
      try {
        if (pairs.remove(pair.peer, pair) && pair.timer != null) {
          pair.timer.cancel(false);
        }
      } finally {
        lock.unlock();
      }
    }
  }

  private void deliver(Pair pair, Stream stream) {
    try (stream) {
      Incoming handler;
      lock.lock();
      try {
        handler = handlers.get(stream.mux.name());
      } finally {
        lock.unlock();
      }
      if (handler == null || !pair.origin.equals(livePeer(pair.peer))) {
        stream.mux.reset(MuxException.REFUSED_STREAM, "Cluster stream unavailable");
      } else {
        handler.handle(pair.peer, stream);
      }
    } catch (IOException ended) {
      log.debug(
          "Cluster stream {} from {} ended: {}",
          stream.mux.name(),
          pair.peer,
          ended.getClass().getSimpleName());
    }
  }

  private void retain(Pair pair) {
    if (pair.session != null && pair.timer != null) {
      pair.timer.cancel(false);
      pair.timer = null;
    }
    pair.streams++;
  }

  private void release(Pair pair) {
    lock.lock();
    try {
      pair.streams--;
      armIdle(pair);
    } finally {
      lock.unlock();
    }
  }

  private void armIdle(Pair pair) {
    if (pair.streams == 0
        && pair.session != null
        && pair.timer == null
        && !pair.draining
        && pairs.get(pair.peer) == pair) {
      // Identity also guards a timer already running when cancelled by an arriving OPEN.
      Object epoch = new Object();
      pair.idleEpoch = epoch;
      pair.timer =
          timers.schedule(() -> expireIdle(pair, epoch), idle.toNanos(), TimeUnit.NANOSECONDS);
    }
  }

  private void expireIdle(Pair pair, Object epoch) {
    lock.lock();
    try {
      if (pairs.get(pair.peer) == pair && pair.idleEpoch == epoch && pair.streams == 0) {
        pair.draining = true;
        try {
          pair.session.goAway(MuxException.NO_ERROR, "Cluster Mux idle");
        } catch (IOException ended) {
          pair.session.close();
        }
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  @PreDestroy
  public void close() {
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      timers.shutdownNow();
      for (Pair pair : pairs.values()) {
        pair.ready.completeExceptionally(new IOException("Cluster Mux shut down"));
        if (pair.dial != null) {
          pair.dial.cancel(true);
        }
        if (pair.session != null) {
          pair.session.close();
        }
      }
      pairs.clear();
      handlers.clear();
    } finally {
      lock.unlock();
    }
  }

  private static void requireType(String type) {
    if (!TYPES.contains(type)) {
      throw new IllegalArgumentException("Unsupported cluster stream type: " + type);
    }
  }
}
