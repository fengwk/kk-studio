package fun.fengwk.kkstudio.web.daemon;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserFileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Source;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Origin-node authority for carriers. No inner Mux or Noise state is held by Studio. */
@Component
@Slf4j
public final class RelayRouter {
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final String TARGET_RELOCATED = "TARGET_RELOCATED";
  private static final long REVIEW_NANOS = TimeUnit.SECONDS.toNanos(15);
  private final RelayGrants grants;
  private final RelayConnections connections;
  private final RelayTarget destination;
  private final ClusterNodeRegistry nodes;
  private final RelayNodeClient remote;
  private final ScheduledExecutorService timers;
  private final Clock clock;
  private final Set<Active> active = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<String, Active> rtc = new ConcurrentHashMap<>();
  private final SystemSettingsSnapshot settings;

  @Bean
  public static RelayConnections relayConnections() {
    return new RelayConnections();
  }

  @Bean(destroyMethod = "shutdownNow")
  public static ScheduledExecutorService relayTimers() {
    var scheduler =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("relay-timer").daemon(true).factory());
    scheduler.setRemoveOnCancelPolicy(true);
    return scheduler;
  }

  public RelayRouter(
      RelayGrants grants,
      RelayConnections connections,
      ClusterNodeRegistry nodes,
      RelayNodeClient remote,
      NotificationBus bus,
      Clock clock,
      @Qualifier("relayTimers") ScheduledExecutorService timers,
      RelayTarget destination,
      SystemSettingsSnapshot settings) {
    this.grants = grants;
    this.connections = connections;
    this.destination = destination;
    this.settings = settings;
    this.nodes = nodes;
    this.remote = remote;
    this.clock = clock;
    this.timers = timers;
    bus.subscribe("chat_space_access", ignored -> reviewActive(), this::reviewActive);
    bus.subscribe("environment_archived", ignored -> reviewActive(), this::reviewActive);
  }

  public Issued issueBrowser(
      BrowserSource source, UUID space, UUID target, String key, BrowserFileIntent file) {
    return grants.issueBrowser(source, space, target, key, file);
  }

  UUID registerTemp(Daemon authenticated, TempPublication report) {
    return destination.register(authenticated, report);
  }

  public void serveDaemon(Daemon source, MuxStream stream) {
    serve(new DaemonSource(source, null), stream, () -> connections.isReady(source));
  }

  public void serve(Source source, MuxStream stream, BooleanSupplier authenticated) {
    try (stream) {
      byte[] params = stream.parameters();
      if (params.length > 512) {
        stream.reset(MuxException.UNAUTHORIZED, "relay denied");
        return;
      }
      Open open = JSON.readValue(params, Open.class);
      if (source instanceof DaemonSource daemon) {
        log.debug(
            "Daemon relay OPEN source={} target={}",
            daemon.daemon().environmentId(),
            open.targetEnvironmentId());
      }
      Grant grant = grants.reserve(open.ticketRef(), open.targetEnvironmentId(), source);
      if (grant == null) {
        stream.reset(MuxException.UNAUTHORIZED, "relay denied");
        return;
      }
      var relay = new Active(grant, stream, authenticated);
      active.add(relay);
      var review = timers.scheduleAtFixedRate(relay::tick, 1, 1, TimeUnit.SECONDS);
      try {
        if (!relay.allowed()) {
          if (!rejectRelocated(grant, stream, authenticated)) {
            stream.reset(MuxException.UNAUTHORIZED, "relay denied");
          }
          return;
        }
        MuxTransport peer = openPeer(grant, relay, Boolean.TRUE.equals(open.rtc()));
        if (peer == null) {
          if (!rejectRelocated(grant, stream, authenticated)) {
            stream.reset(MuxException.REFUSED_STREAM, "relay target unavailable");
          }
          return;
        }
        if (!relay.attach(peer)) {
          return;
        }
        if (grant.expiresAt() <= clock.millis() || !relay.allowed()) {
          stream.reset(MuxException.UNAUTHORIZED, "relay denied");
          return;
        }
        if (relay.stunUrls != null) {
          rtc.put(grant.ticketRef(), relay);
        }
        stream.acknowledge(
            relay.stunUrls == null
                ? new byte[0]
                : JSON.writeValueAsBytes(new RtcSetup(relay.stunUrls)));
        RelayBridge.run(stream, peer);
        if (source instanceof DaemonSource daemon
            && peer instanceof RelayNodeClient.Hop hop
            && log.isDebugEnabled()) {
          log.debug(
              "Daemon relay completed source={} target={} operation={} {}",
              daemon.daemon().environmentId(),
              grant.target().environmentId(),
              grant.operation(),
              hop.carrierSummary());
        }
      } finally {
        rtc.remove(grant.ticketRef(), relay);
        active.remove(relay);
        review.cancel(false);
        relay.close();
      }
    } catch (IOException | RuntimeException failure) {
      // OPEN parameters may contain credentials supplied by an untrusted peer. Never log them.
      log.debug("Relay closed: {}", failure.getClass().getSimpleName());
    }
  }

  // Call only before any downstream OPEN may have been accepted. The caller
  // must request a fresh ticket, subject to full authorization on the new route.
  private boolean rejectRelocated(Grant grant, MuxStream stream, BooleanSupplier authenticated)
      throws IOException {
    if (grant.expiresAt() > clock.millis()
        && authenticated.getAsBoolean()
        && grants.hasReplacement(grant.target())) {
      grants.markRelocated(grant);
      stream.reset(MuxException.REFUSED_STREAM, TARGET_RELOCATED);
      return true;
    }
    return false;
  }

  public void offerRtc(Source source, String ticketRef, String offer, Consumer<String> answer) {
    if (offer.isEmpty() || offer.getBytes(StandardCharsets.UTF_8).length > 16384) {
      return;
    }
    Active relay = rtc.get(ticketRef);
    if (relay != null
        && RelayTickets.sameConnection(relay.grant.source(), source)
        && relay.allowed()) {
      relay.offer(offer, answer);
    }
  }

  void signalDaemon(Daemon peer, RelayRtcSignal signal) {
    if (signal.hasOffer()) {
      offerRtc(
          new DaemonSource(peer, null),
          signal.getTicketRef(),
          signal.getOffer(),
          answer ->
              connections.signal(
                  peer,
                  RelayRtcSignal.newBuilder()
                      .setTicketRef(signal.getTicketRef())
                      .setAnswer(answer)
                      .build()));
    } else {
      Active relay = rtc.get(signal.getTicketRef());
      if (relay != null) {
        if (relay.grant.target().equals(peer) && relay.allowed()) {
          relay.answer(signal.getAnswer());
        }
      } else {
        destination.answerRtc(peer, signal);
      }
    }
  }

  private record Open(String ticketRef, UUID targetEnvironmentId, Boolean rtc) {}

  private record RtcSetup(List<String> stunUrls) {}

  private MuxTransport openPeer(Grant grant, Active activeRelay, boolean rtcRequested)
      throws IOException {
    Daemon target = grant.target();
    byte[] params =
        JSON.writeValueAsBytes(
            new RelayTarget.Open(
                grant.ticketRef(),
                grant.sourceKey(),
                target,
                grant.operation(),
                grant.expiresAt(),
                grant.userId(),
                grant.spaceId(),
                grant.file(),
                grant.execScope(),
                grant.copyScope()));
    var stunUrls = rtcRequested ? settings.get().mux().stunUrls() : null;
    var environment = new EnvironmentId(target.environmentId());
    ClusterOwnerRoute route = nodes.route(environment).orElse(null);
    for (int attempt = 0; attempt < 2 && route != null; attempt++) {
      if (route.local()) {
        RelayTarget.Opened opened = destination.open(target, params, stunUrls);
        if (opened != null) {
          if (!activeRelay.attach(opened)) {
            throw new IOException("Relay closed during target OPEN");
          }
          var timeout = timers.schedule(() -> RelayBridge.close(opened), 10, TimeUnit.SECONDS);
          try {
            if (opened.stream().awaitAcknowledgment().length != 0) {
              throw new IOException("Unexpected relay acknowledgement");
            }
            activeRelay.stunUrls = stunUrls;
            return opened;
          } finally {
            timeout.cancel(false);
          }
        }
      } else {
        var peer = remote.open(route, target, params, rtcRequested);
        if (peer != null) {
          activeRelay.stunUrls = stunUrls;
          return peer;
        }
      }
      // Only absence before an OPEN was accepted is retryable. Never follow a changed generation.
      ClusterOwnerRoute refreshed = nodes.route(environment).orElse(null);
      if (route.equals(refreshed) || !grants.isCurrent(target)) {
        return null;
      }
      route = refreshed;
    }
    return null;
  }

  private void reviewActive() {
    active.forEach(Active::review);
  }

  private final class Active {
    private final Grant grant;
    private final MuxStream source;
    private final BooleanSupplier authenticated;
    private boolean checking;
    private boolean reviewQueued;
    private volatile long deadline = System.nanoTime() + REVIEW_NANOS;
    private MuxTransport peer;
    private boolean closed;
    private List<String> stunUrls;
    private Consumer<String> answer;
    private boolean offered;

    private Active(Grant grant, MuxStream source, BooleanSupplier authenticated) {
      this.grant = grant;
      this.source = source;
      this.authenticated = authenticated;
    }

    private boolean allowed() {
      return authenticated.getAsBoolean() && grants.allowed(grant);
    }

    private synchronized void offer(String offer, Consumer<String> reply) {
      if (closed || offered || grant.expiresAt() <= clock.millis()) {
        return;
      }
      offered = true;
      answer = reply;
      if (peer instanceof RelayNodeClient.Hop hop) {
        hop.offer(
            offer,
            sdp -> {
              if (allowed()) {
                answer(sdp);
              }
            });
        return;
      }
      if (!connections.signal(
          grant.target(),
          RelayRtcSignal.newBuilder().setTicketRef(grant.ticketRef()).setOffer(offer).build())) {
        answer = null;
      }
    }

    private synchronized void answer(String sdp) {
      if (closed || answer == null || grant.expiresAt() <= clock.millis()) {
        return;
      }
      Consumer<String> reply = answer;
      answer = null;
      reply.accept(sdp);
    }

    private void tick() {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        close();
      } else if (remaining <= REVIEW_NANOS / 2) {
        review();
      }
    }

    private synchronized void review() {
      if (closed) {
        return;
      }
      if (checking) {
        reviewQueued = true;
        return;
      }
      checking = true;
      Thread.startVirtualThread(
          () -> {
            long started = System.nanoTime();
            try {
              if (!allowed()) {
                close();
              } else {
                deadline = started + REVIEW_NANOS;
              }
            } catch (RuntimeException failure) {
              close();
            } finally {
              synchronized (this) {
                checking = false;
                if (reviewQueued) {
                  reviewQueued = false;
                  review();
                }
              }
            }
          });
    }

    private synchronized boolean attach(MuxTransport transport) {
      if (closed) {
        RelayBridge.close(transport);
        return false;
      }
      peer = transport;
      return true;
    }

    private synchronized void close() {
      if (!closed) {
        closed = true;
        RelayBridge.close(source);
        if (peer != null) {
          RelayBridge.close(peer);
        }
      }
    }
  }
}
