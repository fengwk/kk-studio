package fun.fengwk.kkstudio.platform.daemon.server;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDisabledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest.Execution;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExpectedFile;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.protocol.Invoke;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.Recover;
import fun.fengwk.kkstudio.platform.daemon.protocol.Settings;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Environment daemon 的服务端会话核心：组合准入与会话注册、单连接会话、调用跟踪、上传协调、IDE 命令与更新控制。 */
public final class EnvironmentDaemonServer
    implements DaemonSessions,
        EnvironmentIdeStreams,
        EnvironmentLocalTurnClients,
        EnvironmentCapabilityTransport {

  private static final Logger LOG = System.getLogger(EnvironmentDaemonServer.class.getName());

  private record PendingAdmission(
      DaemonAdmission.Admitted ticket, UUID leaseToken, Runnable closeTransport) {}

  /** 同一环境串行认领租约、替换票据和注册会话；inventory 只保护会话索引。 */
  private static final class AdmissionState {
    private String daemonInstanceId;
    private PendingAdmission pending;

    private PendingAdmission consume(DaemonAdmission.Admitted ticket) {
      PendingAdmission current = pending;
      if (current == null || current.ticket() != ticket) {
        return null;
      }
      pending = null;
      return current;
    }
  }

  private final DaemonLeaseStore leaseStore;
  private final EnvironmentSessionListener sessionListener;
  private final EnvironmentUpdateListener updateListener;
  private final DaemonResourceTicketService ticketService;
  private final Supplier<EnvironmentServerSettings> settingsSupplier;
  private final EnvironmentConfigSource configSource;
  private final Executor configExecutor;
  private final ExecutionExitReceiptLookup exitReceiptLookup;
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
  private final Map<EnvironmentId, AdmissionState> admissions = new ConcurrentHashMap<>();
  private final ReentrantLock[] admissionLocks = new ReentrantLock[64];
  private final AtomicLong connectionGenerations = new AtomicLong();
  private volatile boolean draining;

  public EnvironmentDaemonServer(
      DaemonLeaseStore leaseStore,
      EnvironmentConfigSource configSource,
      EnvironmentSessionListener sessionListener,
      EnvironmentUpdateListener updateListener,
      DaemonResourceTicketService ticketService,
      Supplier<EnvironmentServerSettings> settings,
      Executor configExecutor,
      ExecutionExitReceiptLookup exitReceiptLookup,
      Clock clock) {
    this(
        leaseStore,
        configSource,
        sessionListener,
        updateListener,
        ticketService,
        settings,
        configExecutor,
        exitReceiptLookup,
        clock,
        null);
  }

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
      ExecutionCallHandler executionCallHandler) {
    this.transferCoordinator =
        new DaemonTransferCoordinator(Objects.requireNonNull(clock, "clock"));
    this.leaseStore = Objects.requireNonNull(leaseStore, "leaseStore");
    for (int i = 0; i < admissionLocks.length; i++) {
      admissionLocks[i] = new ReentrantLock();
    }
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
  }

  @Override
  public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
    return leaseStore.routeGeneration(environmentId);
  }

  @Override
  public DaemonAdmission admit(DaemonRegistration registration, Runnable closeTransport) {
    EnvironmentId environmentId = registration.environmentId();

    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      if (draining) {
        return new DaemonAdmission.RetryLater(Duration.ofSeconds(5));
      }
      return admitLocked(registration, closeTransport);
    } finally {
      lock.unlock();
    }
  }

  private ReentrantLock admissionLock(EnvironmentId environmentId) {
    return admissionLocks[Math.floorMod(environmentId.hashCode(), admissionLocks.length)];
  }

  private DaemonAdmission admitLocked(DaemonRegistration registration, Runnable closeTransport) {
    EnvironmentId environmentId = registration.environmentId();
    String instanceId = registration.daemonInstanceId().toString();
    LeaseBindResult bind =
        leaseStore.tryAcquire(
            environmentId,
            registration.token(),
            registration.daemonInstanceId(),
            registration.peerStatic(),
            registration.expectedGeneration(),
            settings().heartbeatTimeout());
    return switch (bind) {
      case LeaseBindResult.Rejected rejected -> new DaemonAdmission.Rejected();
      case LeaseBindResult.RetryLater retryLater -> new DaemonAdmission.RetryLater(
          Duration.ofSeconds(5));
      case LeaseBindResult.Acquired acquired -> {
        AdmissionState state =
            admissions.computeIfAbsent(environmentId, ignored -> new AdmissionState());
        PendingAdmission old = state.pending;
        if (old != null) {
          old.closeTransport().run();
        }
        DaemonConnectionSession previous = sessionOf(environmentId);
        if (previous != null) {
          previous.close();
        }
        String previousInstance = state.daemonInstanceId;
        state.daemonInstanceId = instanceId;
        DaemonAdmission.Admitted admitted =
            new DaemonAdmission.Admitted(environmentId, instanceId, acquired.routeGeneration());
        state.pending = new PendingAdmission(admitted, acquired.leaseToken(), closeTransport);
        if (previousInstance != null && !previousInstance.equals(instanceId)) {
          abandonInvocationsForChangedInstance(environmentId);
        }
        yield admitted;
      }
    };
  }

  /**
   * Daemon 实例已更换：在途调用不可能再收到原实例的回执，逐个以“结果不确定”失败并释放其传输资源。
   *
   * <p>通知失败只记录告警，不影响其余调用与准入流程。
   */
  private void abandonInvocationsForChangedInstance(EnvironmentId environmentId) {
    for (ActiveInvocation active : invocationTracker.takeAbandonedInvocations(environmentId)) {
      try {
        active.listener.onError(
            new EnvironmentCapabilitySendUncertainException(
                "Environment daemon instance changed for "
                    + environmentId
                    + "; capability invocation outcome is uncertain."));
      } catch (RuntimeException error) {
        LOG.log(
            Level.WARNING,
            "failed to notify abandoned invocation "
                + active.invocationId
                + " on "
                + environmentId
                + ": "
                + error.getClass().getSimpleName());
      }
      transferCoordinator.releaseAllTransfers(active, ticketService);
    }
  }

  @Override
  public void abandon(DaemonAdmission.Admitted admitted) {
    Objects.requireNonNull(admitted, "admitted");
    PendingAdmission pending;
    ReentrantLock lock = admissionLock(admitted.environmentId());
    lock.lock();
    try {
      AdmissionState state = admissions.get(admitted.environmentId());
      pending = state == null ? null : state.consume(admitted);
    } finally {
      lock.unlock();
    }
    if (pending != null) {
      try {
        leaseStore.release(admitted.environmentId(), pending.leaseToken());
      } catch (RuntimeException error) {
        LOG.log(
            Level.WARNING,
            "failed to disconnect abandoned admission for "
                + admitted.environmentId()
                + ": "
                + error.getClass().getSimpleName());
      }
    }
  }

  @Override
  public DaemonSession open(
      DaemonAdmission.Admitted admitted, DaemonControlChannel control, EnvironmentIdeStream ide) {
    Objects.requireNonNull(admitted, "admitted");
    Objects.requireNonNull(control, "control");
    EnvironmentId environmentId = admitted.environmentId();
    DaemonConnectionSession session;
    PendingAdmission pending;
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      AdmissionState state = admissions.get(environmentId);
      pending = state == null ? null : state.consume(admitted);
      if (pending == null) {
        throw new IllegalStateException("no active admission found for " + environmentId);
      }
      session = draining ? null : registerSession(admitted, control, ide, pending.leaseToken());
    } finally {
      lock.unlock();
    }
    if (session == null) {
      closePendingAdmission(environmentId, pending);
      throw new IllegalStateException("daemon server is draining");
    }

    Envelope settingsEnvelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.SETTINGS)
            .setEnvironmentId(environmentId.value().toString())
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
    for (EnvironmentId environmentId : environmentIds) {
      revokeInvalidRoute(environmentId);
    }
  }

  /** LISTEN resync: recheck all local active and pending route tokens. */
  public void resyncInvalidRoutes() {
    var current = new HashSet<EnvironmentId>();
    synchronized (inventory) {
      current.addAll(sessions.keySet());
    }
    current.addAll(admissions.keySet());
    revokeInvalidRoutes(current);
  }

  private void revokeInvalidRoute(EnvironmentId environmentId) {
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      AdmissionState state = admissions.get(environmentId);
      PendingAdmission pending = state == null ? null : state.pending;
      if (pending != null && !leaseStore.hasActiveLeaseToken(environmentId, pending.leaseToken())) {
        state.pending = null;
        pending.closeTransport().run();
      }
      DaemonConnectionSession session = sessionOf(environmentId);
      if (session != null && !leaseStore.hasActiveLeaseToken(environmentId, session.leaseToken())) {
        session.close();
      }
    } finally {
      lock.unlock();
    }
  }

  /** Close both pending and opened connections after the card is deleted. */
  public void environmentDeleted(EnvironmentId environmentId) {
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      AdmissionState state = admissions.remove(environmentId);
      if (state != null && state.pending != null) {
        state.pending.closeTransport().run();
        leaseStore.release(environmentId, state.pending.leaseToken());
      }
      DaemonConnectionSession session = sessionOf(environmentId);
      if (session != null) {
        session.close();
      }
    } finally {
      lock.unlock();
    }
  }

  /** 配置变更通知：只对当前持有本地会话的 Environment 重新读取权威配置。 */
  public void environmentChanged(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    if (sessionOf(environmentId) == null) {
      return;
    }
    scheduleConfigSync(environmentId);
  }

  /** LISTEN 重连或 resync：对本节点当前持有的全部会话重新读取权威配置。 */
  public void resyncEnvironmentConfigs() {
    List<EnvironmentId> current;
    synchronized (inventory) {
      current = List.copyOf(sessions.keySet());
    }
    for (EnvironmentId environmentId : current) {
      scheduleConfigSync(environmentId);
    }
  }

  private void scheduleConfigSync(EnvironmentId environmentId) {
    ConfigSyncCoordinator.State state = configSyncs.schedule(environmentId);
    if (state == null) {
      return;
    }
    try {
      configExecutor.execute(() -> runConfigSync(environmentId, state));
    } catch (RuntimeException error) {
      configSyncs.rejected(environmentId, state);
      DaemonFailures.log(
          EnvironmentDaemonServer.class,
          "environment config scheduling for " + environmentId,
          error);
    }
  }

  private void runConfigSync(EnvironmentId environmentId, ConfigSyncCoordinator.State state) {
    while (configSyncs.begin(environmentId, state)) {
      try {
        DaemonConnectionSession session = sessionOf(environmentId);
        if (session != null) {
          session.reconcileEnvironmentConfig();
        }
      } catch (RuntimeException error) {
        DaemonFailures.log(
            EnvironmentDaemonServer.class,
            "environment config reconciliation for " + environmentId,
            error);
      }
      if (!configSyncs.repeat(environmentId, state)) {
        return;
      }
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
  public Optional<EnvironmentLocalTurnClient> localTurn(UUID environmentUuid) {
    EnvironmentId environmentId =
        EnvironmentId.of(Objects.requireNonNull(environmentUuid, "environmentId"));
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
      UUID invocationId,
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
        && !EnvironmentCapabilityIds.AGENT_CONTEXT.equals(capabilityId)) {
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
    UUID invocationId = Uuids.parseCanonical(request.call().id(), "call.id");

    if (updateCoordinator.isUpdating(environmentId)) {
      throw new EnvironmentCapabilityBusyException(
          "environment " + environmentId + " is being updated");
    }
    DaemonConnectionSession session = requireReadySession(environmentId, descriptor.id().value());
    if (expectedDaemonInstanceId != null
        && !expectedDaemonInstanceId.toString().equals(session.daemonInstanceId())) {
      throw new EnvironmentDaemonInstanceMismatchException();
    }
    validateRequiredWorkdirShape(session.daemonOperatingSystem(), descriptor, request.call());
    UUID leaseToken = session.leaseToken();
    requireHeldLease(environmentId, leaseToken, descriptor.id().value());

    ActiveInvocation active =
        newActiveInvocation(
            environmentId, invocationId, descriptor.id().value(), listener, session);

    DaemonOfferResult outcome;
    RuntimeException sendFailure = null;
    session.stateLock().lock();
    try {
      DaemonConnectionSession.CapabilityState capabilityState =
          session.capabilityState(descriptor.id().value());
      if (capabilityState != DaemonConnectionSession.CapabilityState.ENABLED) {
        if (!session.isReady()
            || !session.isCurrent()
            || !leaseToken.equals(session.leaseToken())) {
          throw unavailable(environmentId, descriptor.id().value());
        }
        requireHeldLease(environmentId, leaseToken, descriptor.id().value());
        if (capabilityState == DaemonConnectionSession.CapabilityState.DISABLED) {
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
      Envelope invokeEnvelope = invokeEnvelope(environmentId, invocationId, request, settings());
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

  /** 组装 INVOKE：能力参数原样透传，输出上限取自当前 settings，图片档位按能力身份确定。 */
  private static Envelope invokeEnvelope(
      EnvironmentId environmentId,
      UUID invocationId,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentServerSettings currentSettings) {
    EnvironmentCapabilityDescriptor descriptor = request.descriptor();
    Invoke.Builder invoke =
        Invoke.newBuilder()
            .setCapabilityId(descriptor.id().value())
            .setArgumentsJson(request.call().argumentsJson())
            .setTimeoutMillis(request.timeout().toMillis())
            .setMaxOutputBytes(currentSettings.maxOutputBytes())
            .setImageInputTier(invokeImageInputTier(request, currentSettings));
    Execution execution = request.execution();
    if (execution != null) {
      invoke.setExecution(
          ExecutionIdentity.newBuilder()
              .setExecutionId(execution.executionId().toString())
              .setTurnId(execution.turnId().toString())
              .setCwd(execution.cwd())
              .build());
    }
    if (request.expectedFile() != null) {
      ExpectedFile.Builder expectedFile =
          ExpectedFile.newBuilder().setPath(request.expectedFile().path());
      if (request.expectedFile().sha256() != null) {
        expectedFile.setSha256(request.expectedFile().sha256());
      }
      invoke.setExpectedFile(expectedFile.build());
    }
    return Envelope.newBuilder()
        .setMessageType(MessageType.INVOKE)
        .setEnvironmentId(environmentId.value().toString())
        .setInvocationId(invocationId.toString())
        .setInvoke(invoke.build())
        .build();
  }

  /** Harness calls provide the TURN_START tier; direct calls use the current system setting. */
  private static ImageInputTier invokeImageInputTier(
      EnvironmentCapabilityExecutionRequest request, EnvironmentServerSettings currentSettings) {
    String tier = request.imageInputTier();
    if (tier == null) {
      if (EnvironmentCapabilityIds.FS_READ.equals(request.descriptor().id())) {
        throw new IllegalArgumentException("fs.read requires an explicit image input tier");
      }
      return currentSettings.imageInputTier();
    }
    return switch (tier) {
      case "720P" -> ImageInputTier.P720;
      case "1080P" -> ImageInputTier.P1080;
      case "ORIGINAL" -> ImageInputTier.ORIGINAL;
      default -> throw new IllegalArgumentException("unsupported image input tier: " + tier);
    };
  }

  @Override
  public EnvironmentCapabilityExecutionHandle attach(
      EnvironmentId environmentId,
      UUID invocationId,
      String capability,
      EnvironmentCapabilityExecutionListener listener) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(listener, "listener");

    EnvironmentCapabilityCatalog.require(new EnvironmentCapabilityId(capability));
    if (draining) {
      throw unavailable(environmentId, "invocation " + invocationId);
    }
    DaemonConnectionSession session =
        requireReadySession(environmentId, "invocation " + invocationId);
    UUID leaseToken = session.leaseToken();
    requireHeldLease(environmentId, leaseToken, "invocation " + invocationId);

    ActiveInvocation active =
        newActiveInvocation(environmentId, invocationId, capability, listener, session);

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
              .setEnvironmentId(environmentId.value().toString())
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
      session.close();
      return active;
    }
    return active;
  }

  /** Grant registry for owner-node authorization producers and relay admission consumers. */
  public DaemonGrantRegistry grantRegistry() {
    return grantRegistry;
  }

  public void drain() {
    draining = true;
    executionExecutor.shutdownNow();
    // 等待已通过 draining 检查的准入和会话登记完成，避免漏扫新加的环境。
    for (ReentrantLock lock : admissionLocks) {
      lock.lock();
      lock.unlock();
    }
    for (EnvironmentId environmentId : admissions.keySet()) {
      PendingAdmission pending = takePendingAdmission(environmentId);
      if (pending != null) {
        closePendingAdmission(environmentId, pending);
      }
    }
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
        releaseDrainingLease(session.environmentId(), leaseToken);
      }
    }
    grantRegistry.close();
  }

  private PendingAdmission takePendingAdmission(EnvironmentId environmentId) {
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      AdmissionState state = admissions.get(environmentId);
      if (state == null) {
        return null;
      }
      PendingAdmission pending = state.pending;
      state.pending = null;
      return pending;
    } finally {
      lock.unlock();
    }
  }

  private void closePendingAdmission(EnvironmentId environmentId, PendingAdmission pending) {
    releaseDrainingLease(environmentId, pending.leaseToken());
    try {
      pending.closeTransport().run();
    } catch (RuntimeException error) {
      DaemonFailures.log(EnvironmentDaemonServer.class, "pending transport close", error);
    }
  }

  private void releaseDrainingLease(EnvironmentId environmentId, UUID leaseToken) {
    try {
      leaseStore.release(environmentId, leaseToken);
    } catch (RuntimeException error) {
      DaemonFailures.log(EnvironmentDaemonServer.class, "lease release", error);
    }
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
    DaemonConnectionSession session = sessionOf(active.environmentId);
    if (!draining && session != null) {
      active.deliverCancel(session);
    }
    transferCoordinator.releaseAllTransfers(active, ticketService);
  }

  public boolean isReady(EnvironmentId environmentId) {
    DaemonConnectionSession session = sessionOf(environmentId);
    return session != null && session.isReady();
  }

  public boolean holdsReadyLease(EnvironmentId environmentId) {
    DaemonConnectionSession session = sessionOf(environmentId);
    if (session == null) {
      return false;
    }
    UUID leaseToken = session.leaseToken();
    try {
      return leaseStore.holdsReadyLease(environmentId, leaseToken);
    } catch (RuntimeException error) {
      return false;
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

  /** Snapshot of identities for sessions that are READY at enumeration time. */
  public List<DaemonConnectionIdentity> readyConnectionIdentities() {
    List<DaemonConnectionSession> candidates;
    synchronized (inventory) {
      candidates = List.copyOf(sessions.values());
    }
    return candidates.stream()
        .filter(DaemonConnectionSession::isReady)
        .map(DaemonConnectionSession::identity)
        .toList();
  }

  public void beginUpdate(EnvironmentId environmentId, String operationId) {
    // 与 invoke 一致：会话缺失或未就绪都收敛为 capability 不可用，而不是把 null 会话泄漏成运行时异常。
    DaemonConnectionSession session = requireReadySession(environmentId, "update");
    // 与 invoke 使用同一把会话锁：计数与更新窗口注册对 register/检查必须原子，否则调用可在两者之间登记。
    session.stateLock().lock();
    try {
      int inFlight = invocationTracker.activeInvocationCount(environmentId);
      updateCoordinator.beginUpdate(environmentId, operationId, session, inFlight);
    } finally {
      session.stateLock().unlock();
    }
  }

  public void endUpdate(EnvironmentId environmentId, String operationId) {
    updateCoordinator.endUpdate(environmentId, operationId);
  }

  public boolean isUpdating(EnvironmentId environmentId) {
    return updateCoordinator.isUpdating(environmentId);
  }

  public int activeInvocationCount(EnvironmentId environmentId) {
    return invocationTracker.activeInvocationCount(environmentId);
  }

  public void sendUpdate(EnvironmentId environmentId, DaemonUpdateCommand command) {
    DaemonConnectionSession session = sessionOf(environmentId);
    updateCoordinator.sendUpdate(environmentId, session, command);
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

  public int activeIdeCount() {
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

  private static void validateRequiredWorkdirShape(
      DaemonOperatingSystem operatingSystem,
      EnvironmentCapabilityDescriptor descriptor,
      EnvironmentCapabilityCall call) {
    if (!descriptor.inputSchema().required().contains("workdir")) {
      return;
    }
    JsonNode arguments = JsonValues.readTree(call.argumentsJson());
    JsonNode workdir = arguments.get("workdir");
    try {
      DaemonWorkdirSyntax.requireAbsolute(
          workdir == null || !workdir.isString() ? null : workdir.stringValue(), operatingSystem);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(
          "invalid workdir for capability " + descriptor.id().value() + ": " + error.getMessage(),
          error);
    }
  }

  private static EnvironmentCapabilityUnavailableException unavailable(
      EnvironmentId environmentId, String capabilityId) {
    return new EnvironmentCapabilityUnavailableException(
        environmentId + " is unavailable; " + capabilityId + " cannot be executed");
  }
}
