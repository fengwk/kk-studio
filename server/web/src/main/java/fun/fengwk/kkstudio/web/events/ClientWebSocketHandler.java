package fun.fengwk.kkstudio.web.events;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.relay.FileGrants;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.FileGrantFrame;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Authenticated plaintext Mux carrier and browser event stream lifecycle. */
@Slf4j
@Component
public final class ClientWebSocketHandler extends BinaryWebSocketHandler {

  public static final String PATH = "/ws/client";

  static final long HEARTBEAT_CHECK_INTERVAL_MILLIS = 1_000L;
  static final int LOGIN_REQUIRED_CLOSE_CODE = 4001;
  static final int STUDIO_VERSION_CHANGED_CLOSE_CODE = 4000;

  /** Browser outbound budget is 2 MiB including each 4-byte prefix: one body fits in 2 MiB - 4. */
  private static final long MAX_CLIENT_FRAME_BYTES = 2L * 1024 * 1024 - Integer.BYTES;

  private static final String LOGIN_REQUIRED_REASON = "NOT_AUTHENTICATED";
  private static final String STUDIO_VERSION_CHANGED_REASON = "STUDIO_VERSION_CHANGED";

  private final ApplicationEventHub hub;
  private final EventFrameCodec codec;
  private final UUID eventNodeId;
  private final IdeBrowserUseRegistry browserUseRegistry;
  private final Supplier<ApplicationEventSettings> settingsProvider;
  private final ScheduledThreadPoolExecutor sendScheduler =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().name("events-send-timeout").daemon(true).factory());
  private final LongSupplier nanoClock;
  private final Executor connectionWorker;
  private final AtomicLong accessRevision = new AtomicLong();
  private final Map<String, ClientWebSocketTransport> carriers = new ConcurrentHashMap<>();
  private final Map<UUID, ClientEventConnection> connections = new ConcurrentHashMap<>();
  private final StudioAccountService accounts;
  private final SpaceAccess chatSpaces;
  private final HarnessVisibility harnessVisibility;
  private final ChatSpaceTreeEventPublisher chatSpaceTreePublisher;
  private final ThreadTreeEventPublisher threadTreePublisher;
  private final Executor chatSpaceTreeExecutor;
  private final ScheduledFuture<?> heartbeatTask;
  private final RelayRouter relays;
  private FileGrants fileGrants;

  @Autowired
  public ClientWebSocketHandler(
      ApplicationEventHub hub,
      EventFrameCodec codec,
      Supplier<ApplicationEventSettings> settingsProvider,
      @Qualifier("nodeInstanceId") UUID eventNodeId,
      IdeBrowserUseRegistry browserUseRegistry,
      @Qualifier("applicationEventHeartbeatScheduler") ScheduledExecutorService heartbeatScheduler,
      StudioAccountService accounts,
      SpaceAccess chatSpaces,
      HarnessVisibility harnessVisibility,
      RelayRouter relays,
      FileGrants fileGrants,
      ChatSpaceTreeEventPublisher chatSpaceTreePublisher,
      ThreadTreeEventPublisher threadTreePublisher,
      @Qualifier("applicationEventTreeExecutor") Executor chatSpaceTreeExecutor,
      NotificationBus notifications) {
    this(
        hub,
        codec,
        settingsProvider,
        eventNodeId,
        browserUseRegistry,
        heartbeatScheduler,
        System::nanoTime,
        accounts,
        chatSpaces,
        harnessVisibility,
        relays,
        chatSpaceTreePublisher,
        threadTreePublisher,
        chatSpaceTreeExecutor,
        Thread::startVirtualThread);
    this.fileGrants = fileGrants;
    notifications.subscribe("chat_space_access", ignored -> accessChanged(), this::accessChanged);
  }

  ClientWebSocketHandler(
      ApplicationEventHub hub,
      EventFrameCodec codec,
      Supplier<ApplicationEventSettings> settingsProvider,
      UUID eventNodeId,
      IdeBrowserUseRegistry browserUseRegistry,
      ScheduledExecutorService heartbeatScheduler,
      LongSupplier nanoClock,
      StudioAccountService accounts,
      SpaceAccess chatSpaces,
      HarnessVisibility harnessVisibility,
      RelayRouter relays,
      ChatSpaceTreeEventPublisher chatSpaceTreePublisher,
      ThreadTreeEventPublisher threadTreePublisher,
      Executor chatSpaceTreeExecutor,
      Executor connectionWorker) {
    this.hub = Objects.requireNonNull(hub, "hub");
    this.codec = Objects.requireNonNull(codec, "codec");
    this.eventNodeId = Objects.requireNonNull(eventNodeId, "eventNodeId");
    this.browserUseRegistry = Objects.requireNonNull(browserUseRegistry, "browserUseRegistry");
    this.settingsProvider = Objects.requireNonNull(settingsProvider, "settingsProvider");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.connectionWorker = connectionWorker;
    this.accounts = Objects.requireNonNull(accounts, "accounts");
    this.chatSpaces = Objects.requireNonNull(chatSpaces, "chatSpaces");
    this.harnessVisibility = Objects.requireNonNull(harnessVisibility, "harnessVisibility");
    this.chatSpaceTreePublisher = chatSpaceTreePublisher;
    this.threadTreePublisher = threadTreePublisher;
    this.chatSpaceTreeExecutor = chatSpaceTreeExecutor;
    this.relays = relays;
    sendScheduler.setRemoveOnCancelPolicy(true);
    this.heartbeatTask =
        heartbeatScheduler.scheduleAtFixedRate(
            this::heartbeatTick,
            HEARTBEAT_CHECK_INTERVAL_MILLIS,
            HEARTBEAT_CHECK_INTERVAL_MILLIS,
            TimeUnit.MILLISECONDS);
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) {
    ApplicationEventSettings settings = Objects.requireNonNull(settingsProvider.get(), "settings");
    Session nativeSession = requireNativeSession(session);
    if (!loadReleaseVersion().equals(buildParameter(session))) {
      nativeSession.close(
          STUDIO_VERSION_CHANGED_CLOSE_CODE, STUDIO_VERSION_CHANGED_REASON, Callback.NOOP);
      return;
    }
    String token =
        (String) session.getAttributes().get(StudioAccountHandshakeInterceptor.TOKEN_ATTRIBUTE);
    StudioPrincipal principal =
        (StudioPrincipal) session.getAttributes().get(StudioBrowserSession.PRINCIPAL_ATTRIBUTE);
    if (token == null || principal == null) {
      nativeSession.close(StatusCode.POLICY_VIOLATION, "authentication required", Callback.NOOP);
      return;
    }
    var carrier = new ClientWebSocketTransport(nativeSession, settings.sendTimeoutMillis());
    carriers.put(session.getId(), carrier);
    Thread.startVirtualThread(() -> serve(session.getId(), carrier, token, principal, settings));
  }

  private void serve(
      String id,
      ClientWebSocketTransport carrier,
      String token,
      StudioPrincipal principal,
      ApplicationEventSettings settings) {
    var browser = new BrowserConnection(carrier, token, principal);
    try (MuxSession mux = MuxSession.plaintext(carrier, false)) {
      while (true) {
        MuxStream stream = mux.accept();
        if (stream.name().equals("relay")) {
          Thread.startVirtualThread(
              () -> relays.serve(browser.source, stream, browser::authenticated));
        } else if (!stream.name().equals("events")) {
          stream.reset(MuxException.UNSUPPORTED_STREAM_TYPE, "Unsupported stream type");
        } else if (stream.parameters().length != 0) {
          stream.reset(MuxException.PROTOCOL_ERROR, "events does not take parameters");
        } else {
          Thread.startVirtualThread(() -> serveEvents(stream, settings, browser));
        }
      }
    } catch (IOException ended) {
      log.debug("Browser Mux session {} ended", id, ended);
    } finally {
      carriers.remove(id, carrier);
      try {
        browser.retireEvents();
      } finally {
        try {
          if (fileGrants != null) {
            fileGrants.holderDisconnected(
                browser.source, StudioAccountService.loginSessionId(browser.token));
          }
        } catch (RuntimeException failure) {
          log.warn(
              "Could not stop renewing browser file grants: {}",
              failure.getClass().getSimpleName());
        } finally {
          carrier.close();
        }
      }
    }
  }

  private void serveEvents(
      MuxStream stream, ApplicationEventSettings settings, BrowserConnection browser) {
    var sender = new EventStreamSender(stream, settings, sendScheduler, Thread.currentThread());
    ClientEventConnection state = null;
    try {
      if (!browser.authenticated()) {
        return;
      }
      stream.acknowledge(new byte[0]);
      state = browser.openEvents(settings, sender);
      if (state == null) {
        return;
      }
      sender.start();
      DataInputStream input = new DataInputStream(new BufferedInputStream(stream.input()));
      while (!state.isClosed()) {
        int first = input.read();
        if (first < 0) {
          break;
        }
        long length =
            (long) first << 24
                | input.readUnsignedByte() << 16
                | input.readUnsignedByte() << 8
                | input.readUnsignedByte();
        if (length == 0 || length > MAX_CLIENT_FRAME_BYTES) {
          state.fail(EventFrameCodec.INVALID_FRAME, "Invalid event length", StatusCode.PROTOCOL);
          break;
        }
        byte[] payload = input.readNBytes((int) length);
        if (payload.length != length) {
          throw new EOFException("Truncated event payload");
        }
        String json =
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        state.handle(
            json,
            request -> issueFileGrant(browser, request, sender),
            offer -> {
              if (browser.authenticated()) {
                relays.offerP2p(
                    browser.source,
                    offer.signalId(),
                    offer.environmentId(),
                    offer.daemonInstanceId(),
                    offer.publicKey(),
                    offer.offer(),
                    signal -> {
                      var result =
                          sender.enqueue(
                              codec.p2pAnswer(
                                  offer.signalId(),
                                  signal.hasAnswer() ? signal.getAnswer() : null,
                                  signal.hasFailure() ? signal.getFailure() : null));
                      if (result != EventStreamSender.Result.ACCEPTED
                          && result != EventStreamSender.Result.CLOSED) {
                        failSenderBackpressure(sender);
                      }
                    });
              }
            });
      }
    } catch (EOFException | CharacterCodingException invalid) {
      if (state != null) {
        state.fail(EventFrameCodec.INVALID_FRAME, "Invalid event payload", StatusCode.PROTOCOL);
      }
    } catch (IOException ended) {
      log.debug("Browser events stream ended", ended);
    } catch (RuntimeException failure) {
      log.warn("Browser events stream failed", failure);
      if (state != null) {
        state.fail(
            EventFrameCodec.SEND_FAILED, "Event channel internal failure", StatusCode.SERVER_ERROR);
      }
    } finally {
      if (state == null) {
        sender.finish();
      } else {
        browser.closeEvents(state);
      }
    }
  }

  private void issueFileGrant(
      BrowserConnection browser, FileGrantFrame request, EventStreamSender sender) {
    FileGrants.Result issued = null;
    String status = "DENIED";
    try {
      if (browser.authenticated() && fileGrants != null) {
        issued =
            fileGrants.issue(
                browser.source,
                StudioAccountService.loginSessionId(browser.token),
                request.chatSpaceId(),
                request.environmentId(),
                request.publicKey(),
                new FileGrants.Request(
                    request.environmentId(),
                    request.operationId(),
                    request.cwd(),
                    request.sessionId(),
                    request.threadId(),
                    request.createKey(),
                    request.receiptId()));
      }
    } catch (DomainException rejected) {
      String reason = rejected.reason();
      if ("ENVIRONMENT_OFFLINE".equals(reason)) {
        status = "OFFLINE";
      } else if ("TEMP_RECEIPT_EXPIRED".equals(reason)) {
        status = "EXPIRED";
      } else if ("TEMP_RECEIPT_UNAVAILABLE".equals(reason)) {
        status = "UNAVAILABLE";
      }
    } catch (IllegalArgumentException invalid) {
      status = "INVALID_METADATA";
    } catch (RuntimeException failure) {
      status = "FAILED";
      log.warn("File grant failed: {}", failure.getClass().getSimpleName());
    }
    var result =
        sender.enqueue(
            codec.fileGrantResult(
                request.requestId(),
                issued == null ? null : issued.environmentId(),
                issued == null ? null : issued.daemonInstanceId(),
                issued == null ? null : issued.daemonPublicKey(),
                issued == null || issued.p2p() == null ? null : issued.p2p().stunUrls(),
                status));
    if (result != EventStreamSender.Result.ACCEPTED && result != EventStreamSender.Result.CLOSED) {
      failSenderBackpressure(sender);
    }
  }

  private void failSenderBackpressure(EventStreamSender sender) {
    sender.fail(
        codec.error(EventFrameCodec.BACKPRESSURE, "event queue is full"),
        StatusCode.TRY_AGAIN_LATER,
        "BACKPRESSURE");
  }

  /** Owns auth revocation for all events streams on one physical browser connection. */
  private final class BrowserConnection {
    private final ClientWebSocketTransport carrier;
    private final String token;
    private final StudioPrincipal principal;
    private final BrowserSource source;
    private final Set<ClientEventConnection> events = new HashSet<>();
    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean revoked;

    BrowserConnection(ClientWebSocketTransport carrier, String token, StudioPrincipal principal) {
      this.carrier = carrier;
      this.token = token;
      this.principal = principal;
      this.source = new BrowserSource(principal.userId(), UUID.randomUUID());
    }

    boolean authenticated() {
      if (revoked) {
        return false;
      }
      if (authenticate(accounts, token, source.userId()) == null) {
        loginRequired();
      }
      return !revoked;
    }

    ClientEventConnection openEvents(ApplicationEventSettings settings, EventStreamSender sender) {
      lock.lock();
      try {
        if (revoked) {
          return null;
        }
        ClientEventConnection state =
            ClientWebSocketHandler.this.openEvents(
                token, principal, settings, sender, ignored -> loginRequired());
        events.add(state);
        return state;
      } finally {
        lock.unlock();
      }
    }

    void closeEvents(ClientEventConnection state) {
      try {
        state.disconnect();
      } finally {
        lock.lock();
        try {
          events.remove(state);
        } finally {
          lock.unlock();
        }
        connections.remove(state.connectionId(), state);
      }
    }

    private void loginRequired() {
      // Revoke the stream state (including IDE proof) before sending 4001 on the carrier.
      if (retireEvents()) {
        carrier.close(LOGIN_REQUIRED_CLOSE_CODE, LOGIN_REQUIRED_REASON);
      }
    }

    private boolean retireEvents() {
      List<ClientEventConnection> active;
      lock.lock();
      try {
        if (revoked) {
          return false;
        }
        revoked = true;
        active = List.copyOf(events);
        events.clear();
      } finally {
        lock.unlock();
      }
      // A stream reader can be blocked in a baseline query after its carrier has ended.
      for (ClientEventConnection state : active) {
        try {
          closeEvents(state);
        } catch (RuntimeException failure) {
          log.warn("Failed to release disconnected event stream {}", state.connectionId(), failure);
        }
      }
      return true;
    }
  }

  ClientEventConnection openEvents(
      String token,
      StudioPrincipal principal,
      ApplicationEventSettings settings,
      EventStreamSender sender,
      Consumer<ClientEventConnection> loginRequired) {
    ConnectionIdentity identity = new ConnectionIdentity(eventNodeId, UUID.randomUUID());
    long generation =
        browserUseRegistry.register(
            identity, principal.userId(), StudioAccountService.loginSessionId(token));
    ClientEventConnection state =
        new ClientEventConnection(
            hub,
            codec,
            browserUseRegistry,
            new ClientEventConnection.BrowserRegistration(identity, generation),
            settings.heartbeatIntervalMillis(),
            sender,
            new ClientEventConnection.AccountBinding(
                accounts, token, principal.userId(), loginRequired),
            chatSpaces,
            harnessVisibility,
            new ClientEventConnection.TreeProjection(
                chatSpaceTreePublisher, threadTreePublisher, chatSpaceTreeExecutor),
            accessRevision,
            nanoClock.getAsLong());
    try {
      state.start();
    } catch (RuntimeException failure) {
      state.close();
      throw failure;
    }
    connections.put(identity.connectionId(), state);
    return state;
  }

  @Override
  protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
    var carrier = carriers.get(session.getId());
    if (carrier != null) {
      carrier.receive(message.getPayload());
    }
  }

  @Override
  public void handleTransportError(WebSocketSession session, Throwable exception) {
    close(session.getId());
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    close(session.getId());
  }

  /** Close active carriers and release the event subscriptions and IDE registrations. */
  @PreDestroy
  public void shutdown() {
    heartbeatTask.cancel(false);
    for (ClientEventConnection state : connections.values()) {
      state.shutdown();
    }
    carriers
        .values()
        .forEach(carrier -> carrier.close(StatusCode.SERVICE_RESTART, "Service restart"));
    sendScheduler.shutdownNow();
  }

  void heartbeatTick() {
    long nowNanos = nanoClock.getAsLong();
    for (Map.Entry<UUID, ClientEventConnection> entry : connections.entrySet()) {
      ClientEventConnection state = entry.getValue();
      if (state.isClosed()) {
        connections.remove(entry.getKey(), state);
      } else if (state.tickRunning.compareAndSet(false, true)) {
        connectionWorker.execute(
            () -> {
              try {
                state.authenticationTick(nowNanos);
                state.heartbeat(nowNanos);
              } catch (RuntimeException error) {
                log.warn(
                    "closing event channel session {} after heartbeat tick failure",
                    entry.getKey(),
                    error);
                failCloseSafely(state);
              } finally {
                state.tickRunning.set(false);
              }
            });
      }
    }
  }

  private void accessChanged() {
    // Hints can name a space, an asset, or a user. Visibility is resolved from the current
    // placement and membership, not from the notification payload.
    accessRevision.incrementAndGet();
    for (ClientEventConnection state : connections.values()) {
      if (!state.isClosed() && state.accessReviewRunning.compareAndSet(false, true)) {
        connectionWorker.execute(state::reviewAccessChanges);
      }
    }
  }

  static StudioPrincipal authenticate(StudioAccountService accounts, String token, Long userId) {
    return accounts.authenticate(token).filter(actor -> actor.userId().equals(userId)).orElse(null);
  }

  private static void failCloseSafely(ClientEventConnection state) {
    try {
      state.fail(
          EventFrameCodec.SEND_FAILED, "Event channel internal failure", StatusCode.SERVER_ERROR);
    } catch (RuntimeException closeError) {
      log.warn(
          "failed to close broken event channel connection {}", state.connectionId(), closeError);
    }
  }

  private void close(String sessionId) {
    var carrier = carriers.remove(sessionId);
    if (carrier != null) {
      carrier.close();
    }
  }

  private static String loadReleaseVersion() {
    try (var resource = NodeMuxConnections.class.getResourceAsStream("release-version.txt")) {
      if (resource == null) {
        throw new IllegalStateException("Missing generated Studio release version");
      }
      String version = new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
      if (version.isEmpty() || version.equals("${project.version}")) {
        throw new IllegalStateException("Missing generated Studio release version");
      }
      return version;
    } catch (IOException error) {
      throw new IllegalStateException("Cannot read Studio release version", error);
    }
  }

  private static String buildParameter(WebSocketSession session) {
    if (session.getUri() == null || session.getUri().getQuery() == null) {
      return null;
    }
    String build = null;
    boolean found = false;
    for (String parameter : session.getUri().getQuery().split("&")) {
      int separator = parameter.indexOf('=');
      String name = separator < 0 ? parameter : parameter.substring(0, separator);
      if (name.equals("build")) {
        if (found) {
          return null;
        }
        found = true;
        build = separator < 0 ? "" : parameter.substring(separator + 1);
      }
    }
    return build;
  }

  private static Session requireNativeSession(WebSocketSession session) {
    if (session instanceof NativeWebSocketSession nativeWebSocketSession) {
      Object nativeSession = nativeWebSocketSession.getNativeSession();
      if (nativeSession instanceof Session jettySession) {
        return jettySession;
      }
    }
    throw new IllegalStateException(
        "event channel requires a servlet NativeWebSocketSession with a Jetty native Session");
  }
}
