package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDisabledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.Recover;
import fun.fengwk.kkstudio.platform.daemon.protocol.Settings;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Environment daemon 的服务端会话核心：组合准入与会话注册、单连接会话、调用跟踪、上传协调、IDE 命令与更新控制。 */
public final class EnvironmentDaemonServer
    implements DaemonSessions,
        EnvironmentIdeStreams,
        EnvironmentLocalTurnClients,
        EnvironmentCapabilityTransport {

  private final DaemonLeaseStore leaseStore;
  private final EnvironmentSessionListener sessionListener;
  private final EnvironmentUpdateListener updateListener;
  private final DaemonResourceTicketService ticketService;
  private final Supplier<EnvironmentServerSettings> settingsSupplier;
  private final EnvironmentConfigSource configSource;
  private final Executor configExecutor;
  private final ExecutionExitReceiptLookup exitReceiptLookup;
  private final ExecutionOwnership ownership;
  private final ExecutionCallHandler executionCallHandler;
  private final ThreadPoolExecutor executionExecutor;

  private final DaemonInvocationTracker invocationTracker = new DaemonInvocationTracker();
  private final DaemonGrantRegistry grantRegistry = new DaemonGrantRegistry();
  private final DaemonTransferCoordinator transferCoordinator;
  private final DaemonIdeCoordinator ideCoordinator = new DaemonIdeCoordinator();
  private final DaemonLocalTurnCoordinator localTurnCoordinator = new DaemonLocalTurnCoordinator();
  private final DaemonUpdateCoordinator updateCoordinator = new DaemonUpdateCoordinator();

  private final Object inventory = new Object();
  private final Map<EnvironmentId, DaemonConnectionSession> sessions = new HashMap<>();
  private final ConfigSyncCoordinator configSyncs = new ConfigSyncCoordinator();
  private final DaemonAdmissionCoordinator admissions;
  private final AtomicLong connectionGenerations = new AtomicLong();

  /** Creates a server with an execution-scoped CLI call handler. */
  public EnvironmentDaemonServer(
      DaemonLeaseStore leaseStore,
      EnvironmentConfigSource configSource,
      EnvironmentSessionListener sessionListener,
      EnvironmentUpdateListener updateListener,
      DaemonResourceTicketService ticketService,
      Supplier<EnvironmentServerSettings> settings,
      Executor configExecutor,
      ExecutionExitReceiptLookup exitReceiptLookup,
      Clock clock,
      ExecutionCallHandler executionCallHandler,
      ExecutionOwnership ownership) {
    this.ownership = Objects.requireNonNull(ownership, "ownership");
    this.transferCoordinator =
        new DaemonTransferCoordinator(Objects.requireNonNull(clock, "clock"));
    this.leaseStore = Objects.requireNonNull(leaseStore, "leaseStore");
    this.configSource = Objects.requireNonNull(configSource, "configSource");
    this.sessionListener = Objects.requireNonNull(sessionListener, "sessionListener");
    this.updateListener = Objects.requireNonNull(updateListener, "updateListener");
    this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
    this.settingsSupplier = Objects.requireNonNull(settings, "settings");
    this.configExecutor = Objects.requireNonNull(configExecutor, "configExecutor");
    this.exitReceiptLookup = Objects.requireNonNull(exitReceiptLookup, "exitReceiptLookup");
    this.executionCallHandler = executionCallHandler;
    ThreadFactory executionThreads =
        task -> {
          Thread thread = new Thread(task, "daemon-execution-call");
          thread.setDaemon(true);
          return thread;
        };
    this.executionExecutor =
        new ThreadPoolExecutor(
            4,
            4,
            30L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            executionThreads,
            new ThreadPoolExecutor.AbortPolicy());
    executionExecutor.allowCoreThreadTimeOut(true);
    this.admissions =
        new DaemonAdmissionCoordinator(
            this.leaseStore,
            this.settingsSupplier,
            invocationTracker,
            transferCoordinator,
            ticketService,
            this::sessionOf);
  }

  @Override
  public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
    return leaseStore.routeGeneration(environmentId);
  }

  @Override
  public DaemonAdmission admit(DaemonRegistration registration, Runnable closeTransport) {
    return admissions.admit(registration, closeTransport);
  }

  @Override
  public void abandon(DaemonAdmission.Admitted admitted) {
    Objects.requireNonNull(admitted, "admitted");
    admissions.abandon(admitted);
  }

  @Override
  public DaemonSession open(
      DaemonAdmission.Admitted admitted, DaemonControlChannel control, EnvironmentIdeStream ide) {
    Objects.requireNonNull(admitted, "admitted");
    Objects.requireNonNull(control, "control");
    EnvironmentId environmentId = admitted.environmentId();
    DaemonConnectionSession session =
        admissions.open(
            admitted, leaseToken -> registerSession(admitted, control, ide, leaseToken));

    Envelope settingsEnvelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.SETTINGS)
            .setEnvironmentId(environmentId.value())
            .setSettings(Settings.getDefaultInstance())
            .build();
    if (!session.offer(settingsEnvelope)) {
      session.close();
      return session;
    }
    session.sendInitialEnvironmentConfig();
    return session;
  }

  private DaemonConnectionSession registerSession(
      DaemonAdmission.Admitted admitted,
      DaemonControlChannel control,
      EnvironmentIdeStream ide,
      UUID leaseToken) {
    long gen = connectionGenerations.incrementAndGet();
    DaemonConnectionSession session =
        new DaemonConnectionSession(
            gen,
            admitted.routeGeneration(),
            admitted.environmentId(),
            admitted.daemonInstanceId(),
            leaseToken,
            control,
            ide,
            leaseStore,
            configSource,
            sessionListener,
            updateListener,
            ticketService,
            settingsSupplier,
            exitReceiptLookup,
            executionCallHandler,
            executionExecutor,
            this::isCurrentSession,
            invocationTracker,
            transferCoordinator,
            ideCoordinator,
            localTurnCoordinator,
            updateCoordinator,
            this::removeSession);
    synchronized (inventory) {
      sessions.put(admitted.environmentId(), session);
    }
    session.bindGrantRegistry(grantRegistry);
    return session;
  }

  private boolean isCurrentSession(DaemonConnectionSession session) {
    return sessionOf(session.environmentId()) == session;
  }

  /** Close local pending/open routes whose database lease token has been fenced. */
  public void revokeInvalidRoutes(Iterable<EnvironmentId> environmentIds) {
    admissions.revokeInvalidRoutes(environmentIds);
  }

  /** LISTEN resync: recheck all local active and pending route tokens. */
  public void resyncInvalidRoutes() {
    Set<EnvironmentId> current;
    synchronized (inventory) {
      current = new HashSet<>(sessions.keySet());
    }
    admissions.resyncInvalidRoutes(current);
  }

  /** Close both pending and opened connections after the card is deleted. */
  public void environmentDeleted(EnvironmentId environmentId) {
    admissions.environmentDeleted(environmentId);
  }

  /** 配置变更通知：只对当前持有本地会话的 Environment 重新读取权威配置。 */
  public void environmentChanged(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    if (sessionOf(environmentId) == null) {
      return;
    }
    configSyncs.schedule(environmentId, configExecutor, this::reconcileSessionConfig);
  }

  /** LISTEN 重连或 resync：对本节点当前持有的全部会话重新读取权威配置。 */
  public void resyncEnvironmentConfigs() {
    List<EnvironmentId> current;
    synchronized (inventory) {
      current = List.copyOf(sessions.keySet());
    }
    for (EnvironmentId environmentId : current) {
      configSyncs.schedule(environmentId, configExecutor, this::reconcileSessionConfig);
    }
  }

  private void reconcileSessionConfig(EnvironmentId environmentId) {
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session != null) {
      session.reconcileEnvironmentConfig();
    }
  }

  @Override
  public Optional<EnvironmentIdeStream> local(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session != null
        && session.supports("ide")
        && session.ide() != null
        && leaseStore.holdsReadyLease(environmentId, session.leaseToken())) {
      return Optional.of(session.ide());
    }
    return Optional.empty();
  }

  /** Read-only exchange on the exact local READY route selected by the reconciler. */
  public Optional<CompletableFuture<EnvOperationReceiptResult>> queryEnvOperationReceipts(
      EnvironmentId environmentId,
      UUID daemonInstance,
      UUID routeGeneration,
      EnvOperationReceiptQuery query) {
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null
        || !session.daemonInstanceId().equals(daemonInstance.toString())
        || !session.routeGeneration().equals(routeGeneration)) {
      return Optional.empty();
    }
    return session.queryEnvOperationReceipts(query);
  }

  /** Resolves a local-turn client bound to the current READY identity and route generation. */
  @Override
  public Optional<EnvironmentLocalTurnClient> localTurn(Long environmentNumber) {
    EnvironmentId environmentId =
        EnvironmentId.of(Objects.requireNonNull(environmentNumber, "environmentId"));
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null
        || !session.supports("local-agent")
        || !(session.ide() instanceof EnvironmentAgentTurnStreams)) {
      return Optional.empty();
    }
    try {
      if (!leaseStore.holdsReadyLease(environmentId, session.leaseToken())) {
        return Optional.empty();
      }
    } catch (RuntimeException error) {
      return Optional.empty();
    }
    return Optional.of(
        new DaemonLocalTurnClient(environmentId, session, localTurnCoordinator, leaseStore));
  }

  /**
   * 建立一条在途调用记录：心跳超时后由 {@code expire} 收尾，会话查找始终回到当前绑定。
   *
   * <p>此处只构造状态，不发帧；调用方在同一把会话锁内完成登记与发送。
   */
  private ActiveInvocation newActiveInvocation(
      EnvironmentId environmentId,
      String invocationId,
      String capability,
      EnvironmentCapabilityExecutionListener listener,
      DaemonConnectionSession session) {
    return new ActiveInvocation(
        environmentId,
        invocationId,
        capability,
        listener,
        settings().heartbeatTimeout(),
        session.daemonInstanceId(),
        this::expire,
        () -> sessionOf(environmentId));
  }

  /** 取本环境已 READY 的会话；缺失或未就绪都视为该能力暂不可用。 */
  private DaemonConnectionSession requireReadySession(
      EnvironmentId environmentId, String capabilityId) {
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null || !session.isReady()) {
      throw unavailable(environmentId, capabilityId);
    }
    return session;
  }

  /**
   * 确认会话仍持有权威 ready 租约。
   *
   * <p>租约查询失败视为环境暂不可用，不降级为“允许调用”：调用必须在权威租约成立时才下发。
   */
  private void requireHeldLease(EnvironmentId environmentId, UUID leaseToken, String capabilityId) {
    boolean holdsReady;
    try {
      holdsReady = leaseStore.holdsReadyLease(environmentId, leaseToken);
    } catch (RuntimeException error) {
      throw new EnvironmentCapabilityUnavailableException(
          "database unavailable: " + error.getMessage(), error);
    }
    if (!holdsReady) {
      throw unavailable(environmentId, capabilityId);
    }
  }

  @Override
  public EnvironmentCapabilityExecutionHandle invoke(
      EnvironmentId environmentId,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentCapabilityExecutionListener listener) {
    return invokeOnSession(environmentId, null, request, listener);
  }

  /** Invoke a capability only on the currently selected local READY session for this instance. */
  public EnvironmentCapabilityExecutionHandle invokeOnReadyInstance(
      EnvironmentId environmentId,
      UUID daemonInstanceId,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentCapabilityExecutionListener listener) {
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(request, "request");
    EnvironmentCapabilityId capabilityId = request.descriptor().id();
    if (!EnvironmentCapabilityIds.FS_READ.equals(capabilityId)
        && !EnvironmentCapabilityIds.HOST_DIRECTORIES.equals(capabilityId)
        && !EnvironmentCapabilityIds.AGENT_CONTEXT.equals(capabilityId)
        && !EnvironmentCapabilityIds.HOST_WORKSPACE.equals(capabilityId)) {
      throw new IllegalArgumentException("capability is not a host preparation query");
    }
    return invokeOnSession(environmentId, daemonInstanceId, request, listener);
  }

  private EnvironmentCapabilityExecutionHandle invokeOnSession(
      EnvironmentId environmentId,
      UUID expectedDaemonInstanceId,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentCapabilityExecutionListener listener) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(listener, "listener");

    EnvironmentCapabilityDescriptor descriptor = request.descriptor();
    EnvironmentCapabilityDescriptor catalogDescriptor =
        EnvironmentCapabilityCatalog.require(descriptor.id());
    if (!catalogDescriptor.equals(descriptor)) {
      throw new IllegalArgumentException(
          "capability descriptor does not match EnvironmentCapabilityCatalog: " + descriptor.id());
    }
    String invocationId = request.call().id();
    if (Uuids.parseCanonicalOrNull(invocationId) == null) {
      DecimalLongs.parsePositive(invocationId, "call.id");
    }

    if (updateCoordinator.isUpdating(environmentId)) {
      throw new EnvironmentCapabilityBusyException(
          "environment " + environmentId + " is being updated");
    }
    DaemonConnectionSession session = requireReadySession(environmentId, descriptor.id().value());
    if (expectedDaemonInstanceId != null
        && !expectedDaemonInstanceId.toString().equals(session.daemonInstanceId())) {
      throw new EnvironmentDaemonInstanceMismatchException();
    }
    DaemonProtoMapping.validateRequiredWorkdirShape(
        session.daemonOperatingSystem(), descriptor, request.call());
    UUID leaseToken = session.leaseToken();
    requireHeldLease(environmentId, leaseToken, descriptor.id().value());

    ActiveInvocation active =
        newActiveInvocation(
            environmentId, invocationId, descriptor.id().value(), listener, session);

    DaemonOfferResult outcome;
    RuntimeException sendFailure = null;
    session.stateLock().lock();
    try {
      NegotiatedCapabilities.CapabilityState capabilityState =
          session.capabilityState(descriptor.id().value());
      if (capabilityState != NegotiatedCapabilities.CapabilityState.ENABLED) {
        if (!session.isReady()
            || !session.isCurrent()
            || !leaseToken.equals(session.leaseToken())) {
          throw unavailable(environmentId, descriptor.id().value());
        }
        requireHeldLease(environmentId, leaseToken, descriptor.id().value());
        if (capabilityState == NegotiatedCapabilities.CapabilityState.DISABLED) {
          throw new EnvironmentCapabilityDisabledException();
        }
        throw unavailable(environmentId, descriptor.id().value());
      }
      if (!leaseToken.equals(session.leaseToken())) {
        throw unavailable(environmentId, descriptor.id().value());
      }
      if (updateCoordinator.isUpdating(environmentId)) {
        throw new EnvironmentCapabilityBusyException(
            "environment " + environmentId + " is being updated");
      }
      // 确定未发出的本地协议组装与合法性校验必须在登记在途调用之前完成，避免本地拒绝误关健康连接或残留幽灵调用。
      Envelope invokeEnvelope =
          DaemonProtoMapping.invokeEnvelope(
              environmentId, invocationId, request, settings(), ownership);
      ControlProtocolCodec.validateBinary(invokeEnvelope);
      invocationTracker.register(active);

      try {
        outcome = session.offerResult(invokeEnvelope);
        if (outcome == DaemonOfferResult.ACCEPTED) {
          active.deliveredGeneration = session.generation();
        }
      } catch (RuntimeException error) {
        outcome = DaemonOfferResult.CLOSED;
        sendFailure = error;
      }
    } finally {
      session.stateLock().unlock();
    }
    if (sendFailure != null) {
      session.close();
      return active;
    }
    if (outcome == DaemonOfferResult.ACCEPTED) {
      return active;
    }
    invocationTracker.unregister(active);
    active.markTerminal();
    if (outcome == DaemonOfferResult.BUSY) {
      throw new EnvironmentCapabilityBusyException(
          "daemon outbound queue is full for environment " + environmentId);
    }
    throw unavailable(environmentId, descriptor.id().value());
  }

  @Override
  public EnvironmentCapabilityExecutionHandle attach(
      EnvironmentId environmentId,
      Long invocationId,
      String capability,
      EnvironmentCapabilityExecutionListener listener) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    if (invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    Objects.requireNonNull(listener, "listener");

    EnvironmentCapabilityCatalog.require(new EnvironmentCapabilityId(capability));
    if (admissions.isDraining()) {
      throw unavailable(environmentId, "invocation " + invocationId);
    }
    DaemonConnectionSession session =
        requireReadySession(environmentId, "invocation " + invocationId);
    UUID leaseToken = session.leaseToken();
    requireHeldLease(environmentId, leaseToken, "invocation " + invocationId);

    ActiveInvocation active =
        newActiveInvocation(environmentId, invocationId.toString(), capability, listener, session);

    DaemonOfferResult outcome = null;
    RuntimeException sendFailure = null;
    session.stateLock().lock();
    try {
      if (!session.supports(active.capability) || !leaseToken.equals(session.leaseToken())) {
        throw unavailable(environmentId, "invocation " + invocationId);
      }
      invocationTracker.registerAttach(active);

      Envelope recoverEnvelope =
          Envelope.newBuilder()
              .setMessageType(MessageType.RECOVER)
              .setEnvironmentId(environmentId.value())
              .setInvocationId(invocationId.toString())
              .setRecover(Recover.getDefaultInstance())
              .build();
      try {
        outcome = session.offerResult(recoverEnvelope);
        if (outcome == DaemonOfferResult.ACCEPTED) {
          active.deliveredGeneration = session.generation();
        }
      } catch (RuntimeException error) {
        outcome = DaemonOfferResult.CLOSED;
        sendFailure = error;
      }
    } finally {
      session.stateLock().unlock();
    }

    if (sendFailure != null
        || outcome == DaemonOfferResult.CLOSED
        || outcome == DaemonOfferResult.BUSY) {
      if (listener instanceof EnvironmentCapabilityClaimListener) {
        // Keep the invocation identity fenced for the next claim; this RECOVER cannot start work.
        throw unavailable(environmentId, "invocation " + invocationId);
      }
      session.close();
    }
    return active;
  }

  /** Grant registry for owner-node authorization producers and relay admission consumers. */
  public DaemonGrantRegistry grantRegistry() {
    return grantRegistry;
  }

  public void drain() {
    admissions.beginDrain();
    executionExecutor.shutdownNow();
    // 等待已通过 draining 检查的准入和会话登记完成，避免漏扫新加的环境。
    admissions.awaitAdmissionLocks();
    admissions.drainPendingAdmissions();
    List<DaemonConnectionSession> activeSessions;
    synchronized (inventory) {
      activeSessions = new ArrayList<>(sessions.values());
    }
    for (DaemonConnectionSession session : activeSessions) {
      try {
        session.drain();
      } catch (RuntimeException error) {
        DaemonFailures.log(EnvironmentDaemonServer.class, "control drain", error);
      }
      UUID leaseToken = session.leaseToken();
      if (leaseToken != null) {
        admissions.releaseLease(session.environmentId(), leaseToken);
      }
    }
    grantRegistry.close();
  }

  public void expire(EnvironmentCapabilityExecutionHandle handle) {
    Objects.requireNonNull(handle, "handle");
    if (!(handle instanceof ActiveInvocation active)) {
      throw new IllegalArgumentException("execution handle is not owned by this server");
    }
    synchronized (active) {
      active.cancelled = true;
    }
    if (!invocationTracker.retire(active)) {
      return;
    }
    try {
      DaemonConnectionSession session = sessionOf(active.environmentId);
      if (!admissions.isDraining() && session != null) {
        active.deliverCancel(session);
      }
    } finally {
      transferCoordinator.releaseAllTransfers(active, ticketService);
    }
  }

  public Optional<DaemonRuntimeSnapshot> runtimeStatus(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null) {
      return Optional.empty();
    }
    UUID leaseToken = session.leaseToken();
    try {
      if (!leaseStore.hasActiveLeaseToken(environmentId, leaseToken)) {
        return Optional.empty();
      }
    } catch (RuntimeException error) {
      return Optional.empty();
    }
    return session.runtimeStatus();
  }

  public Optional<DaemonConnectionIdentity> connectionIdentity(EnvironmentId environmentId) {
    DaemonConnectionSession session = sessionOf(environmentId);
    return session != null && session.isReady()
        ? Optional.of(session.identity())
        : Optional.empty();
  }

  /** Snapshot of identities whose sessions are READY and have IDE enabled at enumeration time. */
  public List<DaemonConnectionIdentity> readyIdeIdentities() {
    List<DaemonConnectionSession> candidates;
    synchronized (inventory) {
      candidates = List.copyOf(sessions.values());
    }
    return candidates.stream()
        .filter(session -> session.isReady() && session.supports("ide"))
        .map(DaemonConnectionSession::identity)
        .toList();
  }

  public Optional<DaemonRuntimeSnapshot> updateSnapshot(
      EnvironmentId environmentId, UUID leaseToken) {
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null || !leaseToken.equals(session.leaseToken())) {
      return Optional.empty();
    }
    try {
      requireHeldLease(environmentId, leaseToken, "update");
    } catch (EnvironmentCapabilityUnavailableException unavailable) {
      return Optional.empty();
    }
    return session.isReady() ? session.runtimeStatus() : Optional.empty();
  }

  public void beginUpdate(EnvironmentId environmentId, UUID leaseToken, String operationId) {
    // 与 invoke 一致：会话缺失或未就绪都收敛为 capability 不可用，而不是把 null 会话泄漏成运行时异常。
    DaemonConnectionSession session = requireReadySession(environmentId, "update");
    requireHeldLease(environmentId, leaseToken, "update");
    // 换代先在旧会话锁内关闭并撤销 READY，再注册新会话；锁内只复验原对象，不回查 inventory。
    // 与 invoke 使用同一把会话锁：计数与更新窗口注册对 register/检查必须原子，否则调用可在两者之间登记。
    session.stateLock().lock();
    try {
      if (!leaseToken.equals(session.leaseToken()) || !session.isReady()) {
        throw unavailable(environmentId, "update");
      }
      int inFlight = invocationTracker.activeInvocationCount(environmentId);
      updateCoordinator.beginUpdate(environmentId, operationId, session, inFlight);
    } finally {
      session.stateLock().unlock();
    }
  }

  public void endUpdate(EnvironmentId environmentId, String operationId) {
    updateCoordinator.endUpdate(environmentId, operationId);
  }

  public int activeInvocationCount(EnvironmentId environmentId) {
    return invocationTracker.activeInvocationCount(environmentId);
  }

  public void sendUpdate(EnvironmentId environmentId, DaemonUpdateCommand command) {
    DaemonConnectionSession session = requireReadySession(environmentId, "update");
    requireHeldLease(environmentId, session.leaseToken(), "update");
    session.stateLock().lock();
    try {
      if (!session.isReady()) {
        throw unavailable(environmentId, "update");
      }
      // 会话的 leaseToken 不可变；协调器按会话对象核对准入，禁止转投。
      updateCoordinator.sendUpdate(environmentId, session, command);
    } finally {
      session.stateLock().unlock();
    }
  }

  /** 对指定 Environment 发起一次受管 IDE 请求。 */
  public DaemonIdeCall requestIde(EnvironmentId environmentId, IdeCommand command) {
    if (updateCoordinator.isUpdating(environmentId)) {
      throw new EnvironmentCapabilityBusyException(
          "environment " + environmentId + " is being updated");
    }
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null) {
      throw unavailable(environmentId, "ide");
    }
    return ideCoordinator.requestIde(environmentId, session, command, leaseStore);
  }

  public void abandonIde(UUID invocationId) {
    ideCoordinator.abandonIde(invocationId);
  }

  int activeIdeCount() {
    return ideCoordinator.activeIdeCount();
  }

  private DaemonConnectionSession sessionOf(EnvironmentId environmentId) {
    synchronized (inventory) {
      return sessions.get(environmentId);
    }
  }

  private void removeSession(DaemonConnectionSession session) {
    synchronized (inventory) {
      sessions.remove(session.environmentId(), session);
    }
  }

  private EnvironmentServerSettings settings() {
    return Objects.requireNonNull(settingsSupplier.get(), "settings");
  }

  private static EnvironmentCapabilityUnavailableException unavailable(
      EnvironmentId environmentId, String capabilityId) {
    return new EnvironmentCapabilityUnavailableException(
        environmentId + " is unavailable; " + capabilityId + " cannot be executed");
  }
}
