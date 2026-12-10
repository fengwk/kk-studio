package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class NodeMuxConnectionsTest {

  private static final UUID LOCAL = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID PEER = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final URI TLS_ORIGIN = URI.create("https://cluster.example:8443");

  @Test
  void validatesRegistrationAndRejectsDuplicateHandler() {
    NodeMuxConnections connections = connections(mock(ClusterNodeRegistry.class));
    NodeMuxConnections.Incoming handler = (peer, stream) -> {};
    connections.register("relay", handler);
    assertThrows(IllegalStateException.class, () -> connections.register("relay", handler));
    assertThrows(IllegalArgumentException.class, () -> connections.register("unknown", handler));
    connections.close();
    assertThrows(IllegalStateException.class, () -> connections.register("rpc", handler));
  }

  @Test
  void rejectsDisabledSelfAndNonTlsPeerBeforeDialing() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.liveInternalOrigin(LOCAL)).thenReturn(Optional.of(TLS_ORIGIN));
    NodeMuxConnections disabled = connections(LOCAL, "", registry);
    IOException disabledFailure =
        assertThrows(
            IOException.class,
            () -> disabled.open(PEER, "relay", 0, new byte[0], Duration.ofSeconds(1)));
    assertTrue(disabledFailure.getMessage().contains("release version"));

    NodeMuxConnections self = connections(LOCAL, "build", registry);
    assertThrows(
        IOException.class, () -> self.open(LOCAL, "relay", 0, new byte[0], Duration.ofSeconds(1)));

    when(registry.liveInternalOrigin(PEER))
        .thenReturn(Optional.of(URI.create("http://cluster.example:8080")));
    NodeMuxConnections nonTls = connections(LOCAL, "build", registry);
    IOException tlsFailure =
        assertThrows(
            IOException.class,
            () -> nonTls.open(PEER, "relay", 0, new byte[0], Duration.ofSeconds(1)));
    assertTrue(tlsFailure.getMessage().contains("No live TLS origin"));
    verify(registry).liveInternalOrigin(PEER);
  }

  @Test
  void registryLookupHonorsDeadlineAndInterrupt() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch lookupFinished = new CountDownLatch(1);
    ClusterNodeRegistry slowRegistry = mock(ClusterNodeRegistry.class);
    when(slowRegistry.liveInternalOrigin(LOCAL)).thenReturn(Optional.of(TLS_ORIGIN));
    when(slowRegistry.liveInternalOrigin(PEER))
        .thenAnswer(
            invocation -> {
              entered.countDown();
              boolean released = false;
              while (!released) {
                try {
                  released = release.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  // Keep the controlled lookup blocked until the test releases it.
                }
              }
              lookupFinished.countDown();
              return Optional.of(TLS_ORIGIN);
            });

    NodeMuxConnections timed = connections(LOCAL, "build", slowRegistry);
    try {
      IOException timeout =
          assertThrows(
              IOException.class,
              () -> timed.open(PEER, "relay", 0, new byte[0], Duration.ofMillis(30)));
      assertTrue(timeout.getMessage().contains("lookup timed out"));
      assertTrue(entered.await(1, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      assertTrue(lookupFinished.await(1, TimeUnit.SECONDS));
      timed.close();
    }

    CountDownLatch interruptEntered = new CountDownLatch(1);
    CountDownLatch interruptRelease = new CountDownLatch(1);
    when(slowRegistry.liveInternalOrigin(PEER))
        .thenAnswer(
            invocation -> {
              interruptEntered.countDown();
              boolean released = false;
              while (!released) {
                try {
                  released = interruptRelease.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  // FutureTask cancellation interrupts the lookup; keep it held for deterministic
                  // exit.
                }
              }
              return Optional.of(TLS_ORIGIN);
            });
    NodeMuxConnections interrupted = connections(LOCAL, "build", slowRegistry);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
    Thread opener =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    interrupted.open(PEER, "relay", 0, new byte[0], Duration.ofSeconds(10));
                  } catch (Throwable thrown) {
                    failure.set(thrown);
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                  }
                });
    try {
      assertTrue(interruptEntered.await(1, TimeUnit.SECONDS));
      opener.interrupt();
      opener.join(1_000);
      assertTrue(failure.get() instanceof InterruptedIOException);
      assertTrue(interruptRestored.get());
    } finally {
      interruptRelease.countDown();
      interrupted.close();
    }
  }

  @Test
  void invalidOpenArgumentsDoNotStartRegistryLookup() {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    NodeMuxConnections connections = connections(registry);
    assertThrows(
        IllegalArgumentException.class,
        () -> connections.open(PEER, "unknown", 0, new byte[0], Duration.ofSeconds(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> connections.open(PEER, "relay", 0, new byte[0], Duration.ZERO));
    connections.close();
  }

  @Test
  void failedUpgradeReleasesSlotAndShutdownCancelsTheNextDial() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.liveInternalOrigin(any())).thenReturn(Optional.of(TLS_ORIGIN));
    HttpClient client = mock(HttpClient.class);
    WebSocket.Builder builder = mock(WebSocket.Builder.class);
    when(client.newWebSocketBuilder()).thenReturn(builder);
    when(builder.connectTimeout(any())).thenReturn(builder);
    var pending = new CompletableFuture<WebSocket>();
    var dialStarted = new CountDownLatch(1);
    when(builder.buildAsync(any(), any()))
        .thenReturn(CompletableFuture.failedFuture(new IOException("upgrade failed")))
        .thenAnswer(
            invocation -> {
              dialStarted.countDown();
              return pending;
            });
    try (var connections =
            new NodeMuxConnections(
                LOCAL, registry, mock(ClusterInternalAuthentication.class), client);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var failure =
          assertThrows(
              IOException.class,
              () -> connections.open(PEER, "rpc", 1, new byte[0], Duration.ofSeconds(3)));
      assertInstanceOf(ExecutionException.class, failure.getCause());
      var open =
          executor.submit(
              () -> connections.open(PEER, "rpc", 1, new byte[0], Duration.ofSeconds(3)));
      assertTrue(dialStarted.await(2, TimeUnit.SECONDS));
      connections.close();
      assertInstanceOf(
          IOException.class,
          assertThrows(ExecutionException.class, () -> open.get(2, TimeUnit.SECONDS)).getCause());
      assertThrows(CancellationException.class, () -> pending.get(2, TimeUnit.SECONDS));
      verify(builder, times(2)).buildAsync(any(), any());
    }
  }

  private static NodeMuxConnections connections(ClusterNodeRegistry registry) {
    return connections(LOCAL, "test-build", registry);
  }

  private static NodeMuxConnections connections(
      UUID local, String build, ClusterNodeRegistry registry) {
    return new NodeMuxConnections(
        local,
        build,
        registry,
        mock(ClusterInternalAuthentication.class),
        mock(HttpClient.class),
        Duration.ofSeconds(30));
  }
}
