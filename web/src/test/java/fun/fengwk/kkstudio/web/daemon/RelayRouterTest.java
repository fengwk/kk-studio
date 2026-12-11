package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RelayRouterTest {
  private static final UUID USER = UUID.randomUUID();
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID ENVIRONMENT = UUID.randomUUID();
  private static final String SOURCE_KEY = RelayTickets.encode(new byte[32]);
  private static final String TICKET_REF = "relay-ticket-ref";

  @Test
  void daemonSourceRtcOfferUsesRemoteHopAndReturnsAnswerOnItsReadyControl() throws Exception {
    Daemon origin = new Daemon(ENVIRONMENT, UUID.randomUUID(), UUID.randomUUID(), SOURCE_KEY);
    Daemon other = new Daemon(ENVIRONMENT, UUID.randomUUID(), UUID.randomUUID(), SOURCE_KEY);
    Daemon target = new Daemon(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), SOURCE_KEY);
    // The transport opens on the bound Daemon, while the issued grant also carries an execution.
    DaemonSource openedSource = new DaemonSource(origin, null);
    DaemonSource admittedSource = new DaemonSource(origin, UUID.randomUUID());
    Grant grant =
        new Grant(
            TICKET_REF,
            admittedSource,
            USER,
            SPACE,
            SOURCE_KEY,
            target,
            Operation.FILE,
            Clock.systemUTC().millis() + TimeUnit.MINUTES.toMillis(1),
            null,
            null,
            null,
            false);

    RelayGrants grants = mock(RelayGrants.class);
    when(grants.reserve(eq(TICKET_REF), eq(target.environmentId()), eq(openedSource)))
        .thenReturn(grant);
    when(grants.isCurrent(target)).thenReturn(true);
    when(grants.allowed(grant)).thenReturn(true);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    ClusterOwnerRoute route =
        ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("https://owner.example"));
    when(nodes.route(any(EnvironmentId.class))).thenReturn(Optional.of(route));
    RelayNodeClient remote = mock(RelayNodeClient.class);
    RelayNodeClient.Hop hop = mock(RelayNodeClient.Hop.class);
    try (var peer = MuxPair.open()) {
      var opened = peer.client().open("relay", 1, new byte[0]);
      var accepted = peer.peer().accept();
      accepted.acknowledge(new byte[0]);
      opened.awaitAcknowledgment();
      when(hop.input()).thenReturn(opened.input());
      when(hop.output()).thenReturn(opened.output());
      doAnswer(
              invocation -> {
                opened.close();
                return null;
              })
          .when(hop)
          .close();
      when(remote.open(eq(route), eq(target), any(byte[].class), eq(true))).thenReturn(hop);
      List<String> stunUrls = List.of("stun:stun.example:3478");
      SystemSettings systemSettings = mock(SystemSettings.class);
      when(systemSettings.mux()).thenReturn(new SystemSettings.Mux(stunUrls));
      SystemSettingsSnapshot settings = mock(SystemSettingsSnapshot.class);
      when(settings.get()).thenReturn(systemSettings);
      NotificationCallbacks callbacks = new NotificationCallbacks();
      RelayConnections connections = new RelayConnections();
      CompletableFuture<RelayRtcSignal> sourceAnswer = new CompletableFuture<>();
      ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);

      try (MuxPair sourceConnection = MuxPair.open()) {
        Runnable unregister =
            connections.register(
                origin,
                sourceConnection.client(),
                () -> true,
                "exec"::equals,
                sourceAnswer::complete);
        try {
          RelayRouter router =
              new RelayRouter(
                  grants,
                  connections,
                  nodes,
                  remote,
                  callbacks,
                  Clock.systemUTC(),
                  timers,
                  new RelayTarget(connections, grants, null, Clock.systemUTC()),
                  settings);
          String openJson =
              "{\"ticketRef\":\""
                  + TICKET_REF
                  + "\",\"targetEnvironmentId\":\""
                  + target.environmentId()
                  + "\",\"rtc\":true}";
          MuxStream sourceStream =
              sourceConnection.peer().open("relay", 1, openJson.getBytes(StandardCharsets.UTF_8));
          MuxStream incoming = sourceConnection.client().accept();
          CompletableFuture<Void> serving =
              CompletableFuture.runAsync(() -> router.serveDaemon(origin, incoming));

          String setup = new String(sourceStream.awaitAcknowledgment(), StandardCharsets.UTF_8);
          assertEquals("{\"stunUrls\":[\"stun:stun.example:3478\"]}", setup);
          CompletableFuture<Consumer<String>> reply = new CompletableFuture<>();
          doAnswer(
                  invocation -> {
                    reply.complete(invocation.getArgument(1));
                    return null;
                  })
              .when(hop)
              .offer(eq("offer-sdp"), any());

          RelayRtcSignal offer =
              RelayRtcSignal.newBuilder().setTicketRef(TICKET_REF).setOffer("offer-sdp").build();
          router.signalDaemon(other, offer.toBuilder().setOffer("wrong-source").build());
          router.signalDaemon(origin, offer);
          router.signalDaemon(origin, offer);
          verify(hop, times(1)).offer(any(), any());
          reply.get(5, TimeUnit.SECONDS).accept("answer-sdp");
          RelayRtcSignal answer = sourceAnswer.get(5, TimeUnit.SECONDS);
          assertEquals(TICKET_REF, answer.getTicketRef());
          assertEquals("answer-sdp", answer.getAnswer());
          verify(remote, times(1)).open(eq(route), eq(target), any(byte[].class), eq(true));

          sourceStream.close();
          serving.get(5, TimeUnit.SECONDS);
        } finally {
          unregister.run();
        }
      } finally {
        timers.shutdownNow();
      }
    }
  }

  @Test
  void revocationClosesBothRelayStreamsWithoutClosingEitherOuterSession() throws Exception {
    Daemon target =
        new Daemon(
            ENVIRONMENT, UUID.randomUUID(), UUID.randomUUID(), RelayTickets.encode(new byte[32]));
    BrowserSource source = new BrowserSource(USER, UUID.randomUUID());
    Grant grant =
        new Grant(
            TICKET_REF,
            source,
            USER,
            SPACE,
            SOURCE_KEY,
            target,
            Operation.FILE,
            Clock.systemUTC().millis() + TimeUnit.MINUTES.toMillis(1),
            null,
            null,
            null,
            false);

    RelayGrants grants = mock(RelayGrants.class);
    when(grants.reserve(eq(TICKET_REF), eq(ENVIRONMENT), eq(source))).thenReturn(grant);
    when(grants.isCurrent(target)).thenReturn(true);
    AtomicBoolean revoked = new AtomicBoolean();
    when(grants.allowed(grant)).thenAnswer(ignored -> !revoked.get());
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    when(nodes.route(any(EnvironmentId.class)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    NotificationCallbacks callbacks = new NotificationCallbacks();
    RelayConnections connections = new RelayConnections();
    ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);

    try (MuxPair browser = MuxPair.open();
        MuxPair daemon = MuxPair.open()) {
      Runnable unregister =
          connections.register(
              target, daemon.client(), () -> true, "file"::equals, ignored -> false);
      try {
        RelayRouter router =
            new RelayRouter(
                grants,
                connections,
                nodes,
                mock(RelayNodeClient.class),
                callbacks,
                Clock.systemUTC(),
                timers,
                new RelayTarget(connections, grants, null, Clock.systemUTC()),
                null);
        String openJson =
            "{\"ticketRef\":\""
                + TICKET_REF
                + "\",\"targetEnvironmentId\":\""
                + ENVIRONMENT
                + "\"}";
        MuxStream browserStream =
            browser.client().open("relay", 1, openJson.getBytes(StandardCharsets.UTF_8));
        MuxStream incoming = browser.peer().accept();
        CompletableFuture<Void> serving =
            CompletableFuture.runAsync(() -> router.serve(source, incoming, () -> true));

        MuxStream daemonRelay = daemon.peer().accept();
        daemonRelay.acknowledge(new byte[0]);
        assertArrayEquals(new byte[0], browserStream.awaitAcknowledgment());

        CompletableFuture<Boolean> browserEnded = observesClosure(browserStream);
        CompletableFuture<Boolean> daemonEnded = observesClosure(daemonRelay);
        revoked.set(true);
        callbacks.message("chat_space_access").accept("revoked");

        assertTrue(browserEnded.get(5, TimeUnit.SECONDS));
        assertTrue(daemonEnded.get(5, TimeUnit.SECONDS));
        assertOuterSessionWorks(browser, "browser");
        assertOuterSessionWorks(daemon, "daemon");
        serving.get(5, TimeUnit.SECONDS);
      } finally {
        unregister.run();
      }
    } finally {
      timers.shutdownNow();
    }
  }

  private static CompletableFuture<Boolean> observesClosure(MuxStream stream) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            stream.input().read();
            return false;
          } catch (IOException closed) {
            return true;
          }
        });
  }

  private static void assertOuterSessionWorks(MuxPair pair, String name) throws IOException {
    byte[] payload = name.getBytes(StandardCharsets.UTF_8);
    MuxStream outbound = pair.client().open("outer-session-probe", 1, new byte[0]);
    MuxStream inbound = pair.peer().accept();
    inbound.acknowledge(new byte[0]);
    assertArrayEquals(new byte[0], outbound.awaitAcknowledgment());
    outbound.output().write(payload);
    assertArrayEquals(payload, inbound.input().readNBytes(payload.length));
  }

  private static final class NotificationCallbacks implements NotificationBus {
    private final Map<String, Consumer<String>> messages = new ConcurrentHashMap<>();
    private final Map<String, Runnable> resyncs = new ConcurrentHashMap<>();

    @Override
    public void publish(String topic, String payload) {}

    @Override
    public void publishAll(String topic, List<String> payloads) {}

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
      messages.put(topic, onMessage);
      resyncs.put(topic, onResync);
    }

    Consumer<String> message(String topic) {
      return messages.get(topic);
    }
  }

  record MuxPair(MuxSession client, MuxSession peer) implements AutoCloseable {
    static MuxPair open() throws IOException {
      try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        Socket clientSocket = new Socket("127.0.0.1", listener.getLocalPort());
        Socket peerSocket = listener.accept();
        return new MuxPair(
            MuxSession.plaintext(carrier(clientSocket), true),
            MuxSession.plaintext(carrier(peerSocket), false));
      }
    }

    @Override
    public void close() {
      client.close();
      peer.close();
    }
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream input = socket.getInputStream();
    OutputStream output = socket.getOutputStream();
    return new MuxTransport() {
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
        socket.close();
      }
    };
  }
}
