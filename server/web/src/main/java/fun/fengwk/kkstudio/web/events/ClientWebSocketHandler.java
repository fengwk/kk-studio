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
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry.Registration;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;
import fun.fengwk.kkstudio.platform.orchestration.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.relay.FileGrants;
import fun.fengwk.kkstudio.platform.orchestration.relay.RelayRouter;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.ClientFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.FileGrantFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.IdeUseFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.P2pOffer;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.RefreshFrame;
import fun.fengwk.kkstudio.web.events.EventFrameCodec.SubscriptionFrame;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Authenticated plaintext Mux carrier and browser event stream lifecycle. */
@Slf4j
@Component
public final class ClientWebSocketHandler extends BinaryWebSocketHandler {

  public static final String PATH = "/ws/client";

  static final long HEARTBEAT_CHECK_INTERVAL_MILLIS = 1_000L;
  private static final long AUTHENTICATION_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(59);
  static final int LOGIN_REQUIRED_CLOSE_CODE = 4001;
  static final int STUDIO_VERSION_CHANGED_CLOSE_CODE = 4000;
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
  private final Map<UUID, ConnectionState> connections = new ConcurrentHashMap<>();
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
        if (fileGrants != null) {
          try {
            fileGrants.holderDisconnected(
                browser.source, StudioAccountService.loginSessionId(browser.token));
          } catch (RuntimeException failure) {
            log.warn(
                "Could not stop renewing browser file grants: {}",
                failure.getClass().getSimpleName());
          }
        }
      } finally {
        carrier.close();
      }
    }
  }

  private void serveEvents(
      MuxStream stream, ApplicationEventSettings settings, BrowserConnection browser) {
    var sender = new EventStreamSender(stream, settings, sendScheduler, Thread.currentThread());
    ConnectionState state = null;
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
        if (length == 0 || length > settings.maxBytes() || length > Integer.MAX_VALUE) {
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
                    signal ->
                        sender.enqueue(
                            codec.p2pAnswer(
                                offer.signalId(),
                                signal.hasAnswer() ? signal.getAnswer() : null,
                                signal.hasFailure() ? signal.getFailure() : null)));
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
      if (state != null) {
        browser.closeEvents(state);
      }
      // A terminal application error, if queued, is written before FIN by the sender.
      sender.finish();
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
    if (!sender.enqueue(
        codec.fileGrantResult(
            request.requestId(),
            issued == null ? null : issued.environmentId(),
            issued == null ? null : issued.daemonInstanceId(),
            issued == null ? null : issued.daemonPublicKey(),
            issued == null || issued.p2p() == null ? null : issued.p2p().stunUrls(),
            status))) {
      sender.fail(
          codec.error(EventFrameCodec.BACKPRESSURE, "event queue is full"),
          StatusCode.TRY_AGAIN_LATER,
          "BACKPRESSURE");
    }
  }

  /** Owns auth revocation for all events streams on one physical browser connection. */
  private final class BrowserConnection {
    private final ClientWebSocketTransport carrier;
    private final String token;
    private final StudioPrincipal principal;
    private final BrowserSource source;
    private final Set<ConnectionState> events = new HashSet<>();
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

    ConnectionState openEvents(ApplicationEventSettings settings, EventStreamSender sender) {
      lock.lock();
      try {
        if (revoked) {
          return null;
        }
        ConnectionState state =
            ClientWebSocketHandler.this.openEvents(
                token, principal, settings, sender, ignored -> loginRequired());
        events.add(state);
        return state;
      } finally {
        lock.unlock();
      }
    }

    void closeEvents(ConnectionState state) {
      state.close();
      lock.lock();
      try {
        events.remove(state);
      } finally {
        lock.unlock();
      }
      connections.remove(state.identity.connectionId(), state);
    }

    private void loginRequired() {
      List<ConnectionState> active;
      lock.lock();
      try {
        if (revoked) {
          return;
        }
        revoked = true;
        active = List.copyOf(events);
      } finally {
        lock.unlock();
      }
      // Revoke the stream state (including IDE proof) before sending 4001 on the carrier.
      try {
        active.forEach(ConnectionState::close);
      } finally {
        carrier.close(LOGIN_REQUIRED_CLOSE_CODE, LOGIN_REQUIRED_REASON);
      }
    }
  }

  ConnectionState openEvents(
      String token,
      StudioPrincipal principal,
      ApplicationEventSettings settings,
      EventStreamSender sender,
      Consumer<ConnectionState> loginRequired) {
    ConnectionIdentity identity = new ConnectionIdentity(eventNodeId, UUID.randomUUID());
    long generation =
        browserUseRegistry.register(
            identity, principal.userId(), StudioAccountService.loginSessionId(token));
    ConnectionState state =
        new ConnectionState(
            hub,
            codec,
            browserUseRegistry,
            identity,
            generation,
            settings.heartbeatIntervalMillis(),
            sender,
            token,
            principal.userId(),
            accounts,
            chatSpaces,
            harnessVisibility,
            chatSpaceTreePublisher,
            threadTreePublisher,
            chatSpaceTreeExecutor,
            loginRequired,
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
    for (ConnectionState state : connections.values()) {
      state.shutdown();
    }
    carriers
        .values()
        .forEach(carrier -> carrier.close(StatusCode.SERVICE_RESTART, "Service restart"));
    sendScheduler.shutdownNow();
  }

  /** 测试接缝：立即为所有连接发送一次 heartbeat。 */
  void heartbeat() {
    for (ConnectionState state : connections.values()) {
      state.heartbeatNow();
    }
  }

  void heartbeatTick() {
    long nowNanos = nanoClock.getAsLong();
    for (Map.Entry<UUID, ConnectionState> entry : connections.entrySet()) {
      ConnectionState state = entry.getValue();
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
    for (ConnectionState state : connections.values()) {
      if (!state.isClosed() && state.accessReviewRunning.compareAndSet(false, true)) {
        connectionWorker.execute(state::reviewAccessChanges);
      }
    }
  }

  private static StudioPrincipal authenticate(
      StudioAccountService accounts, String token, UUID userId) {
    return accounts.authenticate(token).filter(actor -> actor.userId().equals(userId)).orElse(null);
  }

  private static void failCloseSafely(ConnectionState state) {
    try {
      state.fail(
          EventFrameCodec.SEND_FAILED, "Event channel internal failure", StatusCode.SERVER_ERROR);
    } catch (RuntimeException closeError) {
      log.warn(
          "failed to close broken event channel connection {}",
          state.identity.connectionId(),
          closeError);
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

  /** 单条 events 流的协议状态：订阅、发送队列和 IDE 使用证明。 */
  static final class ConnectionState {

    private final ApplicationEventHub hub;
    private final EventFrameCodec codec;
    private final IdeBrowserUseRegistry browserUseRegistry;
    private final ConnectionIdentity identity;
    private final long generation;
    private final long heartbeatIntervalMillis;
    private final EventStreamSender sender;
    private final String token;
    private final UUID userId;
    private final StudioAccountService accounts;
    private final SpaceAccess chatSpaces;
    private final HarnessVisibility harnessVisibility;
    private final ChatSpaceTreeEventPublisher chatSpaceTreePublisher;
    private final ThreadTreeEventPublisher threadTreePublisher;
    private final Executor chatSpaceTreeExecutor;
    private final Map<ResourceKey, ChatSpaceTreeEventPublisher.State> chatSpaceTreeStates =
        new HashMap<>();
    private final Map<ResourceKey, ThreadTreeEventPublisher.State> threadTreeStates =
        new HashMap<>();
    private final Consumer<ConnectionState> loginRequired;
    private final AtomicLong accessRevision;
    private final AtomicBoolean tickRunning = new AtomicBoolean();
    private final AtomicBoolean accessReviewRunning = new AtomicBoolean();
    private long lastPeriodicAuthenticationCheckNanos;
    private final Map<ResourceKey, ActiveSubscription> subscriptions = new HashMap<>();

    private record ActiveSubscription(Subscription handle) {}

    /**
     * 单帧超限的 Thread 溢出簿记：记录本连接本订阅已按 {@code snapshot-ref} 逻辑交付的版本，同版本不重复提示，正常快照 或 unsubscribe 清除。只在
     * closeLock 内读写。
     */
    private final Map<ResourceKey, Long> overflowedSnapshotVersions = new HashMap<>();

    private final ReentrantLock closeLock = new ReentrantLock();
    private final List<ActiveSubscription> pendingReleases = new ArrayList<>();
    private long lastHeartbeatNanos;
    private volatile boolean closed;

    private ConnectionState(
        ApplicationEventHub hub,
        EventFrameCodec codec,
        IdeBrowserUseRegistry browserUseRegistry,
        ConnectionIdentity identity,
        long generation,
        long heartbeatIntervalMillis,
        EventStreamSender sender,
        String token,
        UUID userId,
        StudioAccountService accounts,
        SpaceAccess chatSpaces,
        HarnessVisibility harnessVisibility,
        ChatSpaceTreeEventPublisher chatSpaceTreePublisher,
        ThreadTreeEventPublisher threadTreePublisher,
        Executor chatSpaceTreeExecutor,
        Consumer<ConnectionState> loginRequired,
        AtomicLong accessRevision,
        long nowNanos) {
      this.hub = hub;
      this.codec = codec;
      this.browserUseRegistry = browserUseRegistry;
      this.identity = identity;
      this.generation = generation;
      this.heartbeatIntervalMillis = heartbeatIntervalMillis;
      this.sender = sender;
      this.token = token;
      this.userId = userId;
      this.accounts = accounts;
      this.chatSpaces = chatSpaces;
      this.harnessVisibility = harnessVisibility;
      this.chatSpaceTreePublisher = chatSpaceTreePublisher;
      this.threadTreePublisher = threadTreePublisher;
      this.chatSpaceTreeExecutor = chatSpaceTreeExecutor;
      this.loginRequired = loginRequired;
      this.accessRevision = accessRevision;
      this.lastPeriodicAuthenticationCheckNanos = nowNanos;
      this.lastHeartbeatNanos = nowNanos;
    }

    private void start() {
      lockClose();
      try {
        if (closed) {
          return;
        }
        if (!sender.enqueue(
            codec.connected(
                identity.eventNodeId(), identity.connectionId(), heartbeatIntervalMillis))) {
          fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
        }
      } finally {
        unlockClose();
      }
    }

    private boolean isClosed() {
      return closed;
    }

    void handle(
        String payload, Consumer<FileGrantFrame> fileGrantIssuer, Consumer<P2pOffer> p2pOffer) {
      if (closed) {
        return;
      }
      ClientFrame frame;
      try {
        frame = codec.decode(payload);
      } catch (RuntimeException error) {
        fail(
            EventFrameCodec.INVALID_FRAME,
            "invalid frame: " + error.getMessage(),
            StatusCode.PROTOCOL);
        return;
      }
      switch (frame) {
        case SubscriptionFrame subscription -> {
          ResourceKey resource = bindResource(subscription.resource());
          if (subscription.type() == EventFrameCodec.SubscriptionType.SUBSCRIBE) {
            subscribe(
                resource,
                subscription.afterEntryId(),
                subscription.afterTreeVersion(),
                subscription.afterTreeCursor());
          } else {
            unsubscribe(resource);
          }
        }
        case RefreshFrame refresh -> refresh(bindResource(refresh.resource()));
        case IdeUseFrame ideUse -> acceptIdeUse(ideUse.use());
        case FileGrantFrame request -> fileGrantIssuer.accept(request);
        case P2pOffer offer -> p2pOffer.accept(offer);
      }
    }

    private ResourceKey bindResource(ResourceKey resource) {
      if (resource.kind() == ResourceKind.CHAT_SPACES) {
        return new ResourceKey(ResourceKind.CHAT_SPACES, userId);
      }
      return resource;
    }

    private void subscribe(
        ResourceKey resource, UUID afterEntryId, String afterTreeVersion, String afterTreeCursor) {
      while (!closed) {
        long revision = accessRevision.get();
        StudioPrincipal actor = recheckAuthentication();
        if (actor == null) {
          return;
        }
        final UUID treeRootId;
        final boolean readable;
        try {
          boolean threadTree = resource.kind() == ResourceKind.THREAD_TREE;
          treeRootId = threadTree ? visibleThreadRoot(actor, resource.id()) : null;
          readable = threadTree ? treeRootId != null : canRead(resource, actor);
        } catch (RuntimeException error) {
          authorizationFailed(error);
          return;
        }
        lockClose();
        try {
          if (closed) {
            return;
          }
          if (!readable) {
            unsubscribe(resource);
            resourceNotFound(resource);
            return;
          }
          if (subscriptions.containsKey(resource)) {
            return;
          }
        } finally {
          unlockClose();
        }
        if (installSubscription(
            resource, treeRootId, afterEntryId, afterTreeVersion, afterTreeCursor, revision)) {
          return;
        }
      }
    }

    /** The Hub may read/write its upstream lease here; do not hold the connection lock. */
    private boolean installSubscription(
        ResourceKey resource,
        UUID treeRootId,
        UUID afterEntryId,
        String afterTreeVersion,
        String afterTreeCursor,
        long revision) {
      ResourceKey routeResource =
          treeRootId == null ? resource : new ResourceKey(ResourceKind.THREAD_TREE, treeRootId);
      final Subscription handle;
      ActiveSubscription[] current = new ActiveSubscription[1];
      try {
        handle =
            hub.subscribe(
                routeResource,
                signal -> {
                  if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
                      && (signal instanceof Signal.ChatSpaceTreeChanged
                          || signal instanceof Signal.Resync)) {
                    try {
                      chatSpaceTreeExecutor.execute(
                          () -> processChatSpaceTreeHint(resource, current[0]));
                    } catch (RejectedExecutionException rejected) {
                      deliverSignal(resource, current[0], new Signal.Resync());
                    }
                  } else if (resource.kind() == ResourceKind.THREAD_TREE
                      && (signal instanceof Signal.ThreadTreeChanged
                          || signal instanceof Signal.ThreadTreeRefreshRequested
                          || signal instanceof Signal.Resync)) {
                    boolean refresh = signal instanceof Signal.ThreadTreeRefreshRequested;
                    try {
                      chatSpaceTreeExecutor.execute(
                          () -> processThreadTreeHint(resource, current[0], refresh));
                    } catch (RejectedExecutionException rejected) {
                      deliverSignal(resource, current[0], new Signal.Resync());
                    }
                  } else {
                    deliverSignal(resource, current[0], signal);
                  }
                },
                afterEntryId);
      } catch (IllegalArgumentException error) {
        lockClose();
        try {
          if (!closed) {
            resourceNotFound(resource);
          }
        } finally {
          unlockClose();
        }
        return true;
      }
      ChatSpaceTreeEventPublisher.Initial treeInitial = null;
      ThreadTreeEventPublisher.Initial threadTreeInitial = null;
      StudioPrincipal treeActor = null;
      if (resource.kind() == ResourceKind.CHAT_SPACE_TREE
          || resource.kind() == ResourceKind.THREAD_TREE) {
        treeActor = recheckAuthentication();
        if (treeActor == null) {
          handle.close();
          return true;
        }
        UUID authorizedRoot = treeRootId;
        if (resource.kind() == ResourceKind.THREAD_TREE) {
          try {
            authorizedRoot = visibleThreadRoot(treeActor, resource.id());
          } catch (RuntimeException error) {
            handle.close();
            authorizationFailed(error);
            return true;
          }
          if (authorizedRoot == null || !authorizedRoot.equals(treeRootId)) {
            handle.close();
            resourceNotFound(resource);
            return true;
          }
        }
        try {
          if (resource.kind() == ResourceKind.CHAT_SPACE_TREE && chatSpaceTreePublisher != null) {
            treeInitial =
                chatSpaceTreePublisher.initialize(
                    treeActor.userId(), resource.id(), afterTreeVersion);
          } else if (resource.kind() == ResourceKind.THREAD_TREE && threadTreePublisher != null) {
            threadTreeInitial =
                threadTreePublisher.initialize(treeActor, treeRootId, afterTreeCursor);
          } else {
            throw new IllegalStateException("tree event publisher is unavailable");
          }
        } catch (RuntimeException error) {
          handle.close();
          log.warn("Tree baseline projection failed for {}", resource, error);
          enqueueResourceError(
              EventFrameCodec.TREE_SNAPSHOT_FAILED, "authoritative tree snapshot failed", resource);
          return true;
        }
      }
      lockClose();
      try {
        if (!closed && accessRevision.get() == revision && !subscriptions.containsKey(resource)) {
          ActiveSubscription subscription = new ActiveSubscription(handle);
          current[0] = subscription;
          subscriptions.put(resource, subscription);
          if (treeInitial != null) {
            chatSpaceTreeStates.put(
                resource,
                chatSpaceTreePublisher.state(userId, resource.id(), treeInitial.current()));
          }
          if (threadTreeInitial != null) {
            threadTreeStates.put(
                resource,
                threadTreePublisher.state(
                    treeActor,
                    treeRootId,
                    threadTreeInitial.cursor(),
                    threadTreeInitial.current()));
          }
          String treeCursor =
              treeInitial != null
                  ? treeInitial.current().treeVersion()
                  : threadTreeInitial == null ? null : threadTreeInitial.cursor();
          String ack =
              treeCursor == null
                  ? codec.subscribed(resource, handle.cursor())
                  : codec.subscribed(resource, treeCursor);
          if (!sender.enqueue(ack, admission(resource, subscription, null))) {
            fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
          } else {
            Signal initialSignal =
                treeInitial != null
                    ? treeInitial.resync()
                        ? new Signal.Resync()
                        : treeInitial.snapshot() != null
                            ? new Signal.ChatSpaceTreeSnapshot(treeInitial.snapshot())
                            : treeInitial.delta() != null
                                ? new Signal.ChatSpaceTreeDelta(treeInitial.delta())
                                : null
                    : threadTreeInitial != null
                        ? threadTreeInitial.resync()
                            ? new Signal.Resync()
                            : threadTreeInitial.snapshot() != null
                                ? new Signal.ThreadTreeSnapshot(
                                    threadTreeInitial.cursor(), threadTreeInitial.snapshot())
                                : threadTreeInitial.delta() != null
                                    ? new Signal.ThreadTreeDelta(threadTreeInitial.delta())
                                    : null
                        : null;
            if (initialSignal != null) {
              enqueueSignal(resource, subscription, initialSignal);
            }
            // Keep the buffered batch ahead of live deliveries through deliverSignal.
            handle.activate();
          }
          return true;
        }
      } finally {
        unlockClose();
      }
      handle.close();
      return false;
    }

    private void processChatSpaceTreeHint(ResourceKey resource, ActiveSubscription subscription) {
      final ChatSpaceTreeEventPublisher.State treeState;
      lockClose();
      try {
        if (closed || subscription == null || subscriptions.get(resource) != subscription) {
          return;
        }
        treeState = chatSpaceTreeStates.get(resource);
      } finally {
        unlockClose();
      }
      if (treeState == null) {
        return;
      }
      Signal signal;
      treeState.lock.lock();
      try {
        try {
          ChatSpaceTreeEventPublisher.Advance advance = chatSpaceTreePublisher.advance(treeState);
          signal =
              advance.resync()
                  ? new Signal.Resync()
                  : advance.delta() == null ? null : new Signal.ChatSpaceTreeDelta(advance.delta());
        } catch (RuntimeException error) {
          log.warn("ChatSpace tree projection failed for {}", resource, error);
          signal = new Signal.ChatSpaceTreeSnapshotFailed();
        }
        // Keep cursor advancement and frame enqueue in the same per-tree order.
        if (signal != null) {
          deliverSignal(resource, subscription, signal);
        }
      } finally {
        treeState.lock.unlock();
      }
    }

    private void processThreadTreeHint(
        ResourceKey resource, ActiveSubscription subscription, boolean refresh) {
      final ThreadTreeEventPublisher.State treeState;
      lockClose();
      try {
        if (closed || subscription == null || subscriptions.get(resource) != subscription) {
          return;
        }
        treeState = threadTreeStates.get(resource);
      } finally {
        unlockClose();
      }
      if (treeState == null) {
        return;
      }
      Signal signal;
      treeState.lock.lock();
      try {
        try {
          if (refresh) {
            ThreadTreeEventPublisher.Snapshot snapshot = threadTreePublisher.refresh(treeState);
            signal = new Signal.ThreadTreeSnapshot(snapshot.cursor(), snapshot.nodes());
          } else {
            ThreadTreeEventPublisher.Advance advance = threadTreePublisher.advance(treeState);
            signal =
                advance.resync()
                    ? new Signal.Resync()
                    : advance.delta() == null ? null : new Signal.ThreadTreeDelta(advance.delta());
          }
        } catch (RuntimeException error) {
          log.warn("Thread tree projection failed for {}", resource, error);
          signal = new Signal.ThreadTreeSnapshotFailed();
        }
        // Keep cursor advancement and frame enqueue in the same per-tree order.
        if (signal != null) {
          deliverSignal(resource, subscription, signal);
        }
      } finally {
        treeState.lock.unlock();
      }
    }

    private void deliverSignal(
        ResourceKey resource, ActiveSubscription subscription, Signal signal) {
      lockClose();
      try {
        if (closed || subscription == null || subscriptions.get(resource) != subscription) {
          return;
        }
        if (!enqueueSignal(resource, subscription, signal)
            && signal instanceof Signal.ThreadSnapshot) {
          // The publisher advances its cursor only after successful enqueue.
          throw new IllegalStateException("thread snapshot was not queued");
        }
      } finally {
        unlockClose();
      }
    }

    private void unsubscribe(ResourceKey resource) {
      ActiveSubscription released = null;
      lockClose();
      try {
        ActiveSubscription subscription = subscriptions.get(resource);
        if (subscription != null) {
          sender.discardMatching(guard -> ((FrameAdmission) guard).subscription == subscription);
          released = detach(resource);
          if (closeLock.getHoldCount() > 1) {
            pendingReleases.add(released);
            released = null;
          }
        }
      } finally {
        unlockClose();
      }
      if (released != null) {
        releaseSubscriptions(List.of(released));
      }
    }

    private ActiveSubscription detach(ResourceKey resource) {
      overflowedSnapshotVersions.remove(resource);
      chatSpaceTreeStates.remove(resource);
      threadTreeStates.remove(resource);
      return subscriptions.remove(resource);
    }

    private void releaseSubscriptions(List<ActiveSubscription> released) {
      Throwable fatal = null;
      for (ActiveSubscription subscription : released) {
        try {
          subscription.handle().close();
        } catch (RuntimeException | Error error) {
          if (fatal == null) {
            fatal = error;
          } else {
            fatal.addSuppressed(error);
          }
        }
      }
      if (fatal instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (fatal instanceof Error error) {
        throw error;
      }
    }

    /** 获取 closeLock；返回时调用方持有该锁，必须通过 {@link #unlockClose()} 释放。 */
    private void lockClose() {
      closeLock.lock();
    }

    /** 释放 closeLock；最外层释放后，在锁外逐个释放持锁期间延迟的订阅。 */
    private void unlockClose() {
      List<ActiveSubscription> released = List.of();
      if (closeLock.getHoldCount() == 1 && !pendingReleases.isEmpty()) {
        released = List.copyOf(pendingReleases);
        pendingReleases.clear();
      }
      closeLock.unlock();
      releaseSubscriptions(released);
    }

    /** Explicit refresh does not create a subscription. */
    private void refresh(ResourceKey resource) {
      StudioPrincipal actor = closed ? null : recheckAuthentication();
      if (actor == null) {
        return;
      }
      boolean thread = resource.kind() == ResourceKind.THREAD;
      final ActiveSubscription subscription;
      lockClose();
      try {
        if (closed) {
          return;
        }
        boolean chatSpace =
            resource.kind() == ResourceKind.CHAT_SPACE
                || resource.kind() == ResourceKind.CHAT_SPACE_TREE
                || resource.kind() == ResourceKind.CHAT_SPACES;
        if (!thread && resource.kind() != ResourceKind.THREAD_TREE && !chatSpace) {
          enqueueResourceError(
              EventFrameCodec.INVALID_REFRESH_RESOURCE,
              "refresh is not supported for this resource",
              resource);
          return;
        }
        subscription = subscriptions.get(resource);
        if (subscription == null) {
          enqueueResourceError(
              EventFrameCodec.RESOURCE_NOT_SUBSCRIBED,
              "resource is not subscribed on this connection",
              resource);
          return;
        }
      } finally {
        unlockClose();
      }
      final boolean readable;
      try {
        readable = canRead(resource, actor);
      } catch (RuntimeException error) {
        authorizationFailed(error);
        return;
      }
      lockClose();
      try {
        if (closed || subscriptions.get(resource) != subscription) {
          return;
        }
        if (!readable) {
          deny(resource, subscription);
        } else if (!(thread
            ? hub.requestThreadSnapshot(subscription.handle())
            : resource.kind() == ResourceKind.THREAD_TREE
                ? hub.requestThreadTreeSnapshot(subscription.handle())
                : hub.requestChatSpaceRefresh(resource))) {
          enqueueResourceError(
              thread
                  ? EventFrameCodec.THREAD_SNAPSHOT_FAILED
                  : EventFrameCodec.TREE_SNAPSHOT_FAILED,
              thread
                  ? "thread snapshot could not be requested"
                  : "resource refresh could not be requested",
              resource);
        }
      } finally {
        unlockClose();
      }
    }

    private void resourceNotFound(ResourceKey resource) {
      enqueueResourceError(EventFrameCodec.RESOURCE_NOT_FOUND, "Resource not found", resource);
    }

    private void deny(ResourceKey resource, ActiveSubscription subscription) {
      lockClose();
      try {
        if (!closed && subscriptions.get(resource) == subscription) {
          unsubscribe(resource);
          resourceNotFound(resource);
        }
      } finally {
        unlockClose();
      }
    }

    private void enqueueResourceError(String code, String message, ResourceKey resource) {
      if (!sender.enqueue(codec.error(code, message, resource))) {
        fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
      }
    }

    /** 登录复核后，在同一 closeLock 内完成 ide-use 裁决与 ack。 */
    private void acceptIdeUse(IdeBrowserUse usage) {
      if (closed || recheckAuthentication() == null) {
        return;
      }
      lockClose();
      try {
        if (closed) {
          return;
        }
        Registration registration = browserUseRegistry.accept(identity, generation, usage);
        switch (registration.acceptance()) {
          case ACCEPTED, UNCHANGED -> {
            if (!sender.enqueue(codec.ideUseAccepted(usage.revision(), registration.intents()))) {
              fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
            }
          }
          case BROWSER_SESSION_MISMATCH -> rejectIdeUse(
              "browserSessionId is fixed for this connection");
          case REVISION_CONFLICT -> rejectIdeUse(
              "ide-use revision must increase and keep identical content for the same revision");
          case DISCONNECTED -> {
            // closeLock 已与关闭互斥；这里只在登记已释放时安全忽略。
          }
        }
      } finally {
        unlockClose();
      }
    }

    private void rejectIdeUse(String message) {
      if (!sender.enqueue(codec.error(EventFrameCodec.IDE_USE_REJECTED, message))) {
        fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
      }
    }

    /**
     * 资源信号编码为帧后入队。
     *
     * <p>完整快照本身超出单帧 UTF-8 预算时只对该资源改发 {@code snapshot-ref}（Thread 带真实 DTO
     * version，执行树不带），订阅与事件流保持。Thread 同版本不重复提示；后续可发送快照照常投递。队列容量或字节预算耗尽时以 BACKPRESSURE 重置流。
     *
     * @return 该资源是否已接受本次投递（正常帧或 {@code snapshot-ref}，含同版本去重）；真实失败或已关闭时为 {@code false}，Thread
     *     发布器据此决定是否推进订阅游标
     */
    private boolean enqueueSignal(
        ResourceKey resource, ActiveSubscription subscription, Signal signal) {
      Signal delivered = signal;
      String frame;
      if (delivered instanceof Signal.ThreadSnapshotFailed) {
        frame =
            codec.error(
                EventFrameCodec.THREAD_SNAPSHOT_FAILED,
                "authoritative thread snapshot failed",
                resource);
      } else if (delivered instanceof Signal.Resync) {
        frame = codec.resync(resource);
      } else if (delivered instanceof Signal.ThreadTreeSnapshotFailed
          || delivered instanceof Signal.ChatSpaceTreeSnapshotFailed) {
        String message =
            delivered instanceof Signal.ThreadTreeSnapshotFailed
                ? "authoritative thread-tree snapshot failed"
                : "authoritative chat-space tree snapshot failed";
        frame = codec.error(EventFrameCodec.TREE_SNAPSHOT_FAILED, message, resource);
      } else {
        frame = codec.event(resource, delivered);
      }
      BooleanSupplier guard = admission(resource, subscription, delivered);
      if (!sender.enqueue(frame, guard)) {
        if (sender.exceedsFrameBudget(frame) && isOversizedSnapshotFrame(delivered)) {
          return enqueueSnapshotRef(resource, delivered, guard);
        }
        fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
        return false;
      }
      if (isOversizedSnapshotFrame(delivered)) {
        // 正常快照已交付：该资源不处于溢出提示状态。
        overflowedSnapshotVersions.remove(resource);
      }
      return true;
    }

    /** Large projections fall back to the resource's authoritative HTTP snapshot. */
    private static boolean isOversizedSnapshotFrame(Signal signal) {
      return signal instanceof Signal.ThreadSnapshot
          || signal instanceof Signal.ThreadTreeSnapshot
          || signal instanceof Signal.ChatSpaceTreeSnapshot
          || signal instanceof Signal.ChatSpaceTreeDelta
          || signal instanceof Signal.ThreadTreeDelta;
    }

    /**
     * 按资源提示“快照放不进单帧”：Thread 携带快照的真实 DTO version，执行树不带 version。
     *
     * <p>同一订阅内重复的相同 Thread 版本只提示一次；提示入队成功即视为该资源的逻辑交付，客户端据此回读 HTTP 权威事实并重新基准，因此不暂停订阅、不清空后续事实。version
     * 一律取快照的真实 DTO 值，严格 codec 拒绝缺失值，不在此合成或回退任何替代值。
     *
     * @return ref 已入队或同版本已逻辑交付时为 {@code true}；入队失败（已以 BACKPRESSURE 收尾）时为 {@code false}
     */
    private boolean enqueueSnapshotRef(ResourceKey resource, Signal signal, BooleanSupplier guard) {
      Long version = null;
      if (signal instanceof Signal.ThreadSnapshot snapshot) {
        version = snapshot.snapshot().getVersion();
        if (version != null && version.equals(overflowedSnapshotVersions.get(resource))) {
          return true; // 同一版本已逻辑交付：不重复提示，也不制造 HTTP 回读循环。
        }
      }
      // 严格 codec 要求 Thread 必须携带真实 version；缺失即编码错误，不在此合成或回退任何替代值。
      if (!sender.enqueue(codec.snapshotRef(resource, version), guard)) {
        fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
        return false;
      }
      if (version != null) {
        overflowedSnapshotVersions.put(resource, version);
      }
      return true;
    }

    private void heartbeat(long nowNanos) {
      lockClose();
      try {
        if (closed
            || nowNanos - lastHeartbeatNanos
                < TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis)) {
          return;
        }
        lastHeartbeatNanos = nowNanos;
        enqueueHeartbeat();
      } finally {
        unlockClose();
      }
    }

    private void heartbeatNow() {
      lockClose();
      try {
        if (!closed) {
          enqueueHeartbeat();
        }
      } finally {
        unlockClose();
      }
    }

    private void enqueueHeartbeat() {
      if (!sender.enqueue(codec.heartbeat())) {
        fail(EventFrameCodec.BACKPRESSURE, "event queue is full", StatusCode.TRY_AGAIN_LATER);
      }
    }

    private void authenticationTick(long nowNanos) {
      // Explicit actions and notification reviews do not postpone the fallback.
      if (!closed
          && nowNanos - lastPeriodicAuthenticationCheckNanos >= AUTHENTICATION_INTERVAL_NANOS) {
        lastPeriodicAuthenticationCheckNanos = nowNanos;
        reviewSubscriptions();
      }
    }

    private void reviewAccessChanges() {
      long reviewed;
      do {
        try {
          do {
            reviewed = accessRevision.get();
            reviewSubscriptions();
          } while (!closed && accessRevision.get() != reviewed);
        } finally {
          accessReviewRunning.set(false);
        }
        // Catch a notice received between the last revision check and releasing the worker slot.
      } while (!closed
          && accessRevision.get() != reviewed
          && accessReviewRunning.compareAndSet(false, true));
    }

    private void reviewSubscriptions() {
      final Map<ResourceKey, ActiveSubscription> current;
      lockClose();
      try {
        if (closed) {
          return;
        }
        current = Map.copyOf(subscriptions);
      } finally {
        unlockClose();
      }
      StudioPrincipal actor = recheckAuthentication();
      if (actor == null) {
        return;
      }
      try {
        for (var entry : current.entrySet()) {
          if (!canRead(entry.getKey(), actor)) {
            deny(entry.getKey(), entry.getValue());
          }
        }
      } catch (RuntimeException error) {
        authorizationFailed(error);
      }
    }

    private BooleanSupplier admission(
        ResourceKey resource, ActiveSubscription subscription, Signal signal) {
      return switch (resource.kind()) {
        case THREAD, THREAD_TREE, CANVAS, CHAT_SPACE, CHAT_SPACE_TREE -> new FrameAdmission(
            resource, subscription, null);
        case ACTOR_THREADS -> new FrameAdmission(
            resource,
            subscription,
            signal instanceof Signal.ActorThreadsChanged changed ? changed.rootThreadId() : null);
        case INTERACTIONS -> signal instanceof Signal.InteractionsChanged changed
            ? new FrameAdmission(resource, subscription, changed.rootThreadId())
            : null;
        case CHAT_SPACES, ENVIRONMENTS -> null;
      };
    }

    private final class FrameAdmission implements BooleanSupplier {
      private final ResourceKey resource;
      private final ActiveSubscription subscription;
      private final UUID eventRoot;

      private FrameAdmission(
          ResourceKey resource, ActiveSubscription subscription, UUID eventRoot) {
        this.resource = resource;
        this.subscription = subscription;
        this.eventRoot = eventRoot;
      }

      @Override
      public boolean getAsBoolean() {
        while (true) {
          long revision = accessRevision.get();
          lockClose();
          try {
            if (closed || subscriptions.get(resource) != subscription) {
              return false;
            }
          } finally {
            unlockClose();
          }
          StudioPrincipal actor = recheckAuthentication();
          if (actor == null) {
            return false;
          }
          try {
            if (eventRoot != null) {
              if (!harnessVisibility.canReadExecutionRoot(actor, eventRoot)) {
                return false;
              }
            } else if (!canRead(resource, actor)) {
              deny(resource, subscription);
              return false;
            }
          } catch (RuntimeException error) {
            authorizationFailed(error);
            return false;
          }
          // A notice arriving during the authority read invalidates its positive result.
          // Retry instead of losing a tree delta on an unrelated access change.
          if (accessRevision.get() == revision) {
            return true;
          }
        }
      }
    }

    private UUID visibleThreadRoot(StudioPrincipal actor, UUID threadId) {
      HarnessVisibility.VisibleThread visible =
          harnessVisibility.visibleThreads(actor, List.of(threadId)).get(threadId);
      return visible == null ? null : visible.root().rootId();
    }

    private boolean canRead(ResourceKey resource, StudioPrincipal actor) {
      return switch (resource.kind()) {
        case THREAD, THREAD_TREE -> harnessVisibility
            .visibleThreads(actor, List.of(resource.id()))
            .containsKey(resource.id());
        case CANVAS -> chatSpaces
            .visiblePlacement(actor.userId(), ItemKind.CANVAS, resource.id())
            .isPresent();
        case CHAT_SPACE, CHAT_SPACE_TREE -> chatSpaces.isMember(actor.userId(), resource.id());
        case CHAT_SPACES -> true;
        case ACTOR_THREADS, INTERACTIONS, ENVIRONMENTS -> true;
      };
    }

    private void authorizationFailed(RuntimeException error) {
      log.warn(
          "closing event channel connection {} after authorization failure",
          identity.connectionId(),
          error);
      fail(EventFrameCodec.SEND_FAILED, "Authorization check failed", StatusCode.SERVER_ERROR);
    }

    private StudioPrincipal recheckAuthentication() {
      final StudioPrincipal current;
      try {
        current = authenticate(accounts, token, userId);
      } catch (RuntimeException error) {
        log.warn(
            "closing event channel connection {} after authentication recheck failure",
            identity.connectionId(),
            error);
        fail(EventFrameCodec.SEND_FAILED, "Authentication check failed", StatusCode.SERVER_ERROR);
        return null;
      }
      if (current == null) {
        loginRequired.accept(this);
      }
      return current;
    }

    /** 立即撤销订阅与使用证明；发送器以末尾 error + FIN 或背压 RST 结束事件流。 */
    private void fail(String code, String message, int closeCode) {
      try {
        sender.fail(codec.error(code, message), closeCode, code);
      } finally {
        close();
      }
    }

    void close() {
      List<ActiveSubscription> released = List.of();
      List<EnvironmentId> endedEnvironments = List.of();
      closeLock.lock();
      try {
        if (closed) {
          return;
        }
        closed = true;
        // 已失败的发送链保留待投递的 error 帧；正常断线只释放排队帧。
        sender.discard();
        released = List.copyOf(subscriptions.values());
        subscriptions.clear();
        chatSpaceTreeStates.clear();
        threadTreeStates.clear();
        overflowedSnapshotVersions.clear();
        endedEnvironments = browserUseRegistry.unregister(identity, generation);
        if (closeLock.getHoldCount() > 1) {
          pendingReleases.addAll(released);
          released = List.of();
        }
      } finally {
        closeLock.unlock();
      }
      browserUseRegistry.publishConnectionEnded(identity, endedEnvironments);
      releaseSubscriptions(released);
    }

    /** 应用 shutdown：停止该流的事件投递，再由宿主关闭承载。 */
    private void shutdown() {
      fail(
          EventFrameCodec.SEND_FAILED,
          "event channel is shutting down",
          StatusCode.SERVICE_RESTART);
    }
  }
}
