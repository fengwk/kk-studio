package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityFailedException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationError;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.Cancel;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfigResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvironmentConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionExitAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.Recover;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 单个 Daemon 控制连接的会话状态机：实现 {@link DaemonSession}，负责入站信封分派、gate 串行化与锁外回调保序。 */
final class DaemonConnectionSession implements DaemonSession {

  enum CapabilityState {
    UNKNOWN,
    ENABLED,
    DISABLED,
    UNAVAILABLE
  }

  private static final Logger LOG = System.getLogger(DaemonConnectionSession.class.getName());

  private final ReentrantLock gate = new ReentrantLock();
  private final ReentrantLock stateLock = new ReentrantLock();
  private final DaemonCallbackQueue callbacks = new DaemonCallbackQueue();
  private final DaemonCallbackQueue managementCallbacks = new DaemonCallbackQueue();

  private final long generation;
  private final UUID routeGeneration;
  private final EnvironmentId environmentId;
  private final String daemonInstanceId;
  private final UUID leaseToken;
  private final DaemonControlChannel control;
  private final EnvironmentIdeStream ide;
  private final DaemonLeaseStore leaseStore;
  private final EnvironmentConfigSource configSource;
  private final EnvironmentSessionListener sessionListener;
  private final EnvironmentUpdateListener updateListener;
  private final DaemonResourceTicketService ticketService;
  private final Supplier<EnvironmentServerSettings> settingsSupplier;
  private final ExecutionExitReceiptLookup exitReceiptLookup;
  private final ExecutionCallHandler executionCallHandler;
  private final Executor executionExecutor;
  private final Predicate<DaemonConnectionSession> isCurrentSession;
  private final DaemonInvocationTracker invocationTracker;
  private final DaemonTransferCoordinator transferCoordinator;
  private final DaemonIdeCoordinator ideCoordinator;
  private final DaemonLocalTurnCoordinator localTurnCoordinator;
  private final DaemonUpdateCoordinator updateCoordinator;
  private final Consumer<DaemonConnectionSession> onClosed;
  private DaemonGrantRegistry grantRegistry;
  private DaemonGrantRegistry.Sender grantSender;

  private ReceiptExchange receiptExchange;
  private boolean ready;
  private boolean selectionApplied;
  private DaemonControlChannel capabilities;
  private Set<String> enabled = Set.of();
  private boolean cleaned;
  private boolean closeAfterFlush;
  private String daemonVersion;
  private DaemonOperatingSystem daemonOperatingSystem;
  private final DaemonRuntimeStatusMerger runtimeStatus = new DaemonRuntimeStatusMerger();
  private final Map<String, CapabilityConfigurationState> capabilityConfigurationStates =
      new HashMap<>();
  private long lastSentVersion = -1L;
  private EnvironmentConfigSnapshot lastSentConfig;

  private static final class CapabilityConfigurationState {
    private final NavigableSet<Long> outstandingVersions = new TreeSet<>();
    private Long appliedVersion;
    private DaemonCapabilityConfigurationError error;
  }

  DaemonConnectionSession(
      long generation,
      UUID routeGeneration,
      EnvironmentId environmentId,
      String daemonInstanceId,
      UUID leaseToken,
      DaemonControlChannel control,
      EnvironmentIdeStream ide,
      DaemonLeaseStore leaseStore,
      EnvironmentConfigSource configSource,
      EnvironmentSessionListener sessionListener,
      EnvironmentUpdateListener updateListener,
      DaemonResourceTicketService ticketService,
      Supplier<EnvironmentServerSettings> settingsSupplier,
      ExecutionExitReceiptLookup exitReceiptLookup,
      ExecutionCallHandler executionCallHandler,
      Executor executionExecutor,
      Predicate<DaemonConnectionSession> isCurrentSession,
      DaemonInvocationTracker invocationTracker,
      DaemonTransferCoordinator transferCoordinator,
      DaemonIdeCoordinator ideCoordinator,
      DaemonLocalTurnCoordinator localTurnCoordinator,
      DaemonUpdateCoordinator updateCoordinator,
      Consumer<DaemonConnectionSession> onClosed) {
    this.generation = generation;
    this.routeGeneration = Objects.requireNonNull(routeGeneration, "routeGeneration");
    this.environmentId = Objects.requireNonNull(environmentId, "environmentId");
    this.daemonInstanceId = Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    this.leaseToken = Objects.requireNonNull(leaseToken, "leaseToken");
    this.control = Objects.requireNonNull(control, "control");
    this.ide = ide;
    this.leaseStore = Objects.requireNonNull(leaseStore, "leaseStore");
    this.configSource = Objects.requireNonNull(configSource, "configSource");
    this.sessionListener = Objects.requireNonNull(sessionListener, "sessionListener");
    this.updateListener = Objects.requireNonNull(updateListener, "updateListener");
    this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
    this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
    this.exitReceiptLookup = Objects.requireNonNull(exitReceiptLookup, "exitReceiptLookup");
    this.executionCallHandler = executionCallHandler;
    this.executionExecutor = Objects.requireNonNull(executionExecutor, "executionExecutor");
    this.isCurrentSession = Objects.requireNonNull(isCurrentSession, "isCurrentSession");
    this.invocationTracker = Objects.requireNonNull(invocationTracker, "invocationTracker");
    this.transferCoordinator = Objects.requireNonNull(transferCoordinator, "transferCoordinator");
    this.ideCoordinator = Objects.requireNonNull(ideCoordinator, "ideCoordinator");
    this.localTurnCoordinator =
        Objects.requireNonNull(localTurnCoordinator, "localTurnCoordinator");
    this.updateCoordinator = Objects.requireNonNull(updateCoordinator, "updateCoordinator");
    this.onClosed = Objects.requireNonNull(onClosed, "onClosed");
  }

  long generation() {
    return generation;
  }

  UUID routeGeneration() {
    return routeGeneration;
  }

  EnvironmentId environmentId() {
    return environmentId;
  }

  String daemonInstanceId() {
    return daemonInstanceId;
  }

  UUID leaseToken() {
    stateLock.lock();
    try {
      return leaseToken;
    } finally {
      stateLock.unlock();
    }
  }

  @Override
  public boolean isReady() {
    stateLock.lock();
    try {
      return ready && !cleaned;
    } finally {
      stateLock.unlock();
    }
  }

  @Override
  public boolean applyCapabilities(DaemonControlChannel channel, Set<String> selected) {
    Set<String> enabledCapabilities;
    stateLock.lock();
    try {
      if (!ready || cleaned || selectionApplied || !isCurrent()) {
        return false;
      }
      enabledCapabilities = Set.copyOf(selected);
      DaemonControlChannel capabilityChannel = Objects.requireNonNull(channel, "channel");
      boolean persisted;
      try {
        persisted =
            leaseStore.updateNegotiatedCapabilities(environmentId, leaseToken, enabledCapabilities);
      } catch (RuntimeException error) {
        DaemonFailures.log(
            DaemonConnectionSession.class, "negotiated capabilities persistence", error);
        return false;
      }
      if (!persisted) {
        return false;
      }
      selectionApplied = true;
      enabled = enabledCapabilities;
      capabilities = capabilityChannel;
    } finally {
      stateLock.unlock();
    }
    sendCapabilityConfigs(latestSentConfig());
    if (!isReady()) {
      return false;
    }
    recoverActiveInvocations();
    resendPendingExitConfirmations(enabledSnapshot());
    if (!isReady()) {
      return false;
    }
    if (grantRegistry != null) {
      grantRegistry.resend(environmentId, daemonInstanceId, grantSender);
    }
    try {
      sessionListener.onEnvironmentCapabilitiesApplied(environmentId, enabledCapabilities);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class, "environment capabilities applied notification", error);
    }
    return true;
  }

  @Override
  public void capabilitiesClosed(DaemonControlChannel channel) {
    ReceiptExchange pendingReceipt;
    stateLock.lock();
    try {
      if (capabilities != channel) {
        return;
      }
      try {
        leaseStore.clearNegotiatedCapabilities(environmentId, leaseToken);
      } catch (RuntimeException error) {
        DaemonFailures.log(
            DaemonConnectionSession.class, "negotiated capabilities clearing", error);
      }
      capabilities = null;
      enabled = Set.of();
      pendingReceipt = receiptExchange;
      receiptExchange = null;
    } finally {
      stateLock.unlock();
    }
    if (pendingReceipt != null) {
      pendingReceipt.result().cancel(false);
    }
    ideCoordinator.failPendingIdeCalls(this);
    localTurnCoordinator.failPending(this);
  }

  void bindGrantRegistry(DaemonGrantRegistry registry) {
    grantRegistry = Objects.requireNonNull(registry, "registry");
    grantSender = this::offerResult;
    registry.bind(environmentId, daemonInstanceId, grantSender);
  }

  CapabilityState capabilityState(String capability) {
    stateLock.lock();
    try {
      if (!ready || cleaned || !isCurrent() || (selectionApplied && capabilities == null)) {
        return CapabilityState.UNAVAILABLE;
      }
      if (!selectionApplied) {
        return CapabilityState.UNKNOWN;
      }
      return enabled.contains(capability) ? CapabilityState.ENABLED : CapabilityState.DISABLED;
    } finally {
      stateLock.unlock();
    }
  }

  @Override
  public boolean supports(String capability) {
    return capabilityState(capability) == CapabilityState.ENABLED;
  }

  private Set<String> enabledSnapshot() {
    stateLock.lock();
    try {
      return enabled;
    } finally {
      stateLock.unlock();
    }
  }

  boolean isCurrent() {
    return isCurrentSession.test(this);
  }

  DaemonOperatingSystem daemonOperatingSystem() {
    stateLock.lock();
    try {
      return daemonOperatingSystem;
    } finally {
      stateLock.unlock();
    }
  }

  Optional<DaemonRuntimeSnapshot> runtimeStatus() {
    stateLock.lock();
    try {
      DaemonRuntimeSnapshot current = runtimeStatus.current();
      if (current == null) {
        return Optional.empty();
      }
      List<DaemonCapabilityConfigurationStatus> capabilityStatuses =
          capabilityConfigurationStates.entrySet().stream()
              .sorted(Map.Entry.comparingByKey())
              .map(
                  entry -> {
                    CapabilityConfigurationState state = entry.getValue();
                    return new DaemonCapabilityConfigurationStatus(
                        entry.getKey(), state.appliedVersion, state.error);
                  })
              .toList();
      DaemonRuntimeStatus status = current.status();
      return Optional.of(
          new DaemonRuntimeSnapshot(
              current.revision(),
              new DaemonRuntimeStatus(
                  status.daemonVersion(),
                  status.update(),
                  status.configuration(),
                  capabilityStatuses)));
    } finally {
      stateLock.unlock();
    }
  }

  DaemonConnectionIdentity identity() {
    return new DaemonConnectionIdentity(environmentId, daemonInstanceId);
  }

  EnvironmentIdeStream ide() {
    return ide;
  }

  ReentrantLock stateLock() {
    return stateLock;
  }

  void drain() {
    control.drain();
  }

  DaemonOfferResult offerResult(Envelope envelope) {
    DaemonOfferResult outcome;
    stateLock.lock();
    try {
      if (cleaned) {
        return DaemonOfferResult.CLOSED;
      }
      DaemonControlChannel channel =
          ControlProtocolCodec.isManagement(envelope.getMessageType()) ? control : capabilities;
      if (channel == null) {
        return DaemonOfferResult.CLOSED;
      }
      outcome = channel.offer(envelope);
    } finally {
      stateLock.unlock();
    }
    if (envelope.getMessageType() == MessageType.CANCEL
        && (outcome == DaemonOfferResult.BUSY || outcome == DaemonOfferResult.CLOSED)) {
      close();
    }
    return outcome;
  }

  boolean offer(Envelope envelope) {
    try {
      return offerResult(envelope) == DaemonOfferResult.ACCEPTED;
    } catch (RuntimeException error) {
      return false;
    }
  }

  /** 初始控制流：SETTINGS 之后立即下发当前完整卡片配置；缺失卡片明确报错并关闭。 */
  void sendInitialEnvironmentConfig() {
    Optional<EnvironmentConfigSnapshot> snapshot;
    try {
      snapshot = configSource.find(environmentId);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "initial environment config lookup for " + environmentId,
          error);
      return;
    }
    if (snapshot.isEmpty()) {
      failMissingEnvironmentConfig();
      return;
    }
    reconcileEnvironmentConfig(snapshot.get());
  }

  /** 心跳或通知触发的权威配置回读；查询失败保留当前连接，由下一次心跳/通知继续对账。 */
  void reconcileEnvironmentConfig() {
    Optional<EnvironmentConfigSnapshot> snapshot;
    try {
      snapshot = configSource.find(environmentId);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class, "environment config lookup for " + environmentId, error);
      return;
    }
    if (snapshot.isEmpty()) {
      failMissingEnvironmentConfig();
      return;
    }
    reconcileEnvironmentConfig(snapshot.get());
  }

  boolean reconcileEnvironmentConfig(EnvironmentConfigSnapshot snapshot) {
    boolean closeAfterDeliveryFailure = false;
    stateLock.lock();
    try {
      if (cleaned || snapshot.version() <= lastSentVersion) {
        return !cleaned;
      }
      Envelope update =
          Envelope.newBuilder()
              .setMessageType(MessageType.ENVIRONMENT_CONFIG)
              .setEnvironmentId(environmentId.value().toString())
              .setEnvironmentConfig(
                  EnvironmentConfig.newBuilder()
                      .setVersion(snapshot.version())
                      .setConfig(snapshot.config())
                      .build())
              .build();
      DaemonOfferResult result;
      try {
        result = control.offer(update);
      } catch (ControlProtocolException rejection) {
        // 此处抛出的 ControlProtocolException 只可能来自 control.offer → ControlProtocolCodec.encodeFrame →
        // ControlProtocolValidator：
        // ENVIRONMENT_CONFIG 的每条拒绝都由协议校验器构造，正文只是字段路径与规则，不含配置值或存储细节。
        DaemonFailures.logRejection(
            DaemonConnectionSession.class, configStage(snapshot), rejection);
        result = DaemonOfferResult.CLOSED;
      } catch (RuntimeException error) {
        DaemonFailures.log(DaemonConnectionSession.class, configStage(snapshot), error);
        result = DaemonOfferResult.CLOSED;
      }
      if (result == DaemonOfferResult.ACCEPTED) {
        lastSentVersion = snapshot.version();
        lastSentConfig = snapshot;
      } else {
        closeAfterDeliveryFailure = true;
      }
    } finally {
      stateLock.unlock();
    }
    if (closeAfterDeliveryFailure) {
      close();
      return false;
    }
    sendCapabilityConfigs(snapshot);
    return isCurrent();
  }

  /** 配置下发阶段的固定短语；只含实体标识与协议版本号，不放异常正文或配置值。 */
  private String configStage(EnvironmentConfigSnapshot snapshot) {
    return "environment config version " + snapshot.version() + " delivery";
  }

  private EnvironmentConfigSnapshot latestSentConfig() {
    stateLock.lock();
    try {
      return lastSentConfig;
    } finally {
      stateLock.unlock();
    }
  }

  private void sendCapabilityConfigs(EnvironmentConfigSnapshot snapshot) {
    if (snapshot == null) {
      return;
    }
    boolean failed = false;
    boolean statusesChanged = false;
    stateLock.lock();
    try {
      if (!selectionApplied
          || cleaned
          || capabilities == null
          || !isCurrent()
          || snapshot.version() != lastSentVersion) {
        return;
      }
      Set<String> configured = new HashSet<>();
      for (String capability : snapshot.capabilityConfigs().keySet()) {
        if (enabled.contains(capability)) {
          configured.add(capability);
        }
      }
      Set<String> previousCapabilities = Set.copyOf(capabilityConfigurationStates.keySet());
      capabilityConfigurationStates.keySet().retainAll(configured);
      for (String capability : configured.stream().sorted().toList()) {
        CapabilityConfigurationState state =
            capabilityConfigurationStates.computeIfAbsent(
                capability, ignored -> new CapabilityConfigurationState());
        if (state.outstandingVersions.contains(snapshot.version())
            || Objects.equals(state.appliedVersion, snapshot.version())
            || (state.error != null && state.error.version() == snapshot.version())) {
          continue;
        }
        state.outstandingVersions.add(snapshot.version());
        Envelope envelope =
            Envelope.newBuilder()
                .setMessageType(MessageType.CAPABILITY_CONFIG)
                .setEnvironmentId(environmentId.value().toString())
                .setCapabilityConfig(
                    CapabilityConfig.newBuilder()
                        .setCapability(capability)
                        .setVersion(snapshot.version())
                        .setPayload(snapshot.capabilityConfigs().get(capability))
                        .build())
                .build();
        try {
          if (capabilities.offer(envelope) != DaemonOfferResult.ACCEPTED) {
            failed = true;
            break;
          }
        } catch (RuntimeException transportFailure) {
          DaemonFailures.log(
              DaemonConnectionSession.class,
              "capability config delivery for " + capability + " version " + snapshot.version(),
              transportFailure);
          failed = true;
          break;
        }
      }
      statusesChanged = !previousCapabilities.equals(capabilityConfigurationStates.keySet());
    } finally {
      stateLock.unlock();
    }
    if (failed) {
      close();
    } else if (statusesChanged) {
      publishCapabilityConfigurationProblems();
    }
  }

  private void handleCapabilityConfigResult(
      CapabilityConfigResult result, List<Runnable> deferred) {
    boolean changed = false;
    stateLock.lock();
    try {
      if (!selectionApplied) {
        throw new ControlProtocolException("capability config result preceded Applied");
      }
      if (!enabled.contains(result.getCapability())) {
        return;
      }
      CapabilityConfigurationState state =
          capabilityConfigurationStates.get(result.getCapability());
      if (state == null || !state.outstandingVersions.contains(result.getVersion())) {
        return;
      }
      boolean latestAttempt = state.outstandingVersions.last() == result.getVersion();
      state.outstandingVersions.removeIf(version -> version <= result.getVersion());
      if (result.getCode().isEmpty()) {
        if (state.appliedVersion == null || result.getVersion() > state.appliedVersion) {
          state.appliedVersion = result.getVersion();
          if (state.error == null || state.error.version() < result.getVersion()) {
            state.error = null;
          }
          changed = true;
        }
      } else if (latestAttempt) {
        state.error =
            new DaemonCapabilityConfigurationError(
                result.getVersion(),
                result.getCode(),
                result.getField().isEmpty() ? null : result.getField());
        changed = true;
      }
    } finally {
      stateLock.unlock();
    }
    if (changed) {
      deferred.add(this::publishCapabilityConfigurationProblems);
    }
  }

  private void failMissingEnvironmentConfig() {
    Envelope.Builder builder =
        Envelope.newBuilder()
            .setMessageType(MessageType.ERROR)
            .setEnvironmentId(environmentId.value().toString());
    builder.getErrorBuilder().setMessage("environment configuration not found");
    try {
      if (control.offer(builder.build()) == DaemonOfferResult.ACCEPTED) {
        stateLock.lock();
        try {
          closeAfterFlush = true;
        } finally {
          stateLock.unlock();
        }
      }
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "missing environment configuration notification for " + environmentId,
          error);
    }
    close();
  }

  @Override
  public void receive(Envelope envelope) {
    Objects.requireNonNull(envelope, "envelope");
    DaemonTransferCoordinator.PreparedTransfer prepared = null;
    List<Runnable> deferred = new ArrayList<>();
    RuntimeException protocolError = null;
    boolean backlogFull = false;
    ExecutionCallWork executionCallWork = null;

    var queue =
        ControlProtocolCodec.isManagement(envelope.getMessageType())
            ? managementCallbacks
            : callbacks;
    gate.lock();
    try {
      if (queue.full()) {
        backlogFull = true;
      } else {
        try {
          if (envelope.hasEnvironmentId()
              && !environmentId.value().toString().equals(envelope.getEnvironmentId())) {
            throw new ControlProtocolException(
                "envelope environmentId does not match bound connection: "
                    + envelope.getEnvironmentId());
          }
          if (selectionApplied && !admitInvocationCallback(envelope)) {
            return;
          }
          switch (envelope.getMessageType()) {
            case READY -> handleReady(envelope, deferred);
            case HEARTBEAT -> handleHeartbeat(envelope, deferred);
            case RUNTIME_STATUS -> handleRuntimeStatus(envelope);
            case CAPABILITY_CONFIG_RESULT -> {
              requireReady();
              handleCapabilityConfigResult(envelope.getCapabilityConfigResult(), deferred);
            }
            case STARTED -> handleStarted(envelope);
            case PROGRESS -> handleProgress(envelope, deferred);
            case COMPLETED -> handleCompleted(envelope, deferred);
            case FAILED -> handleFailed(envelope, deferred);
            case CANCELLED -> handleCancelled(envelope, deferred);
            case EXECUTION_EXITED -> handleExecutionExited(envelope, deferred);
            case RECOVER_NOT_FOUND -> handleRecoverNotFound(envelope, deferred);
            case RESOURCE_UPLOAD_REQUEST -> prepared = prepareUploadReserve(envelope);
            case RESOURCE_UPLOAD_COMMIT -> prepared = prepareUploadCommit(envelope);
            case UPDATE_RESULT -> {
              requireReady();
              updateCoordinator.handleUpdateResult(
                  environmentId, envelope.getUpdateResult(), updateListener, deferred);
            }
            case IDE_RESULT -> {
              requireReady();
              UUID invocationId = parseInvocationId(envelope);
              ideCoordinator.handleIdeResult(invocationId, envelope.getIdeResult(), this, deferred);
            }
            case GRANT_ACK -> {
              requireReady();
              if (grantRegistry == null) {
                throw new ControlProtocolException("grant registry is not bound");
              }
              grantRegistry.acknowledge(
                  environmentId,
                  daemonInstanceId,
                  grantSender,
                  envelope.getGrantAck().getSequence());
            }
            case ENV_OPERATION_RECEIPT_RESULT -> {
              requireReady();
              handleEnvOperationReceipts(envelope.getEnvOperationReceiptResult(), deferred);
            }
            case LOCAL_TURN_RESULT -> {
              requireReady();
              localTurnCoordinator.handleResult(envelope.getLocalTurnResult(), this, deferred);
            }
            case EXECUTION_CALL -> {
              requireReady();
              executionCallWork =
                  new ExecutionCallWork(parseInvocationId(envelope), envelope.getExecutionCall());
            }
            case ERROR -> handleError(envelope);
            default -> throw new ControlProtocolException(
                "daemon must not send " + envelope.getMessageType() + " to server");
          }
        } catch (RuntimeException error) {
          protocolError = error;
        }
        if (protocolError == null) {
          queue.enqueue(deferred);
        }
      }
    } finally {
      gate.unlock();
    }

    if (backlogFull) {
      if (queue == callbacks) {
        failCallbackBacklog();
      } else {
        close();
      }
      return;
    }
    if (protocolError != null) {
      handleProtocolError(protocolError);
      // 协议违规时已入队的回收（例如非法 COMPLETED 的上传释放）必须在锁外执行。
      drainCallbacks(queue);
      return;
    }
    drainCallbacks(queue);
    if (prepared != null) {
      transferCoordinator.executeTransfer(prepared, ticketService, invocationTracker);
    }
    if (executionCallWork != null) {
      submitExecutionCall(executionCallWork);
    }
  }

  private boolean admitInvocationCallback(Envelope envelope) {
    return switch (envelope.getMessageType()) {
      case STARTED,
          PROGRESS,
          COMPLETED,
          FAILED,
          CANCELLED,
          RECOVER_NOT_FOUND,
          EXECUTION_EXITED,
          RESOURCE_UPLOAD_REQUEST,
          RESOURCE_UPLOAD_COMMIT -> {
        String original =
            invocationTracker.knownCapability(environmentId, parseInvocationId(envelope));
        yield original == null ? isCurrent() : supports(original);
      }
      default -> true;
    };
  }

  private record ExecutionCallWork(UUID invocationId, ExecutionCall call) {}

  private void submitExecutionCall(ExecutionCallWork work) {
    try {
      executionExecutor.execute(() -> handleExecutionCall(work));
    } catch (RejectedExecutionException rejected) {
      sendExecutionResult(
          work.invocationId(), executionFailure(ExecutionErrorCode.EXECUTION_UNAVAILABLE));
    }
  }

  private void handleExecutionCall(ExecutionCallWork work) {
    if (!executionSessionActive()) {
      return;
    }
    if (executionCallHandler == null || !executionCapabilityEnabled(work.call().getOperation())) {
      sendExecutionResult(
          work.invocationId(), executionFailure(ExecutionErrorCode.EXECUTION_UNAVAILABLE));
      return;
    }
    ExecutionResult result;
    try {
      result =
          Objects.requireNonNull(
              executionCallHandler.handle(
                  environmentId, work.invocationId().toString(), work.call()),
              "execution call result");
      ControlProtocolCodec.validateBinary(
          Envelope.newBuilder()
              .setMessageType(MessageType.EXECUTION_RESULT)
              .setEnvironmentId(environmentId.value().toString())
              .setInvocationId(work.invocationId().toString())
              .setExecutionResult(result)
              .build());
    } catch (RuntimeException error) {
      DaemonFailures.log(DaemonConnectionSession.class, "execution call", error);
      result = executionFailure(ExecutionErrorCode.EXECUTION_FAILED);
    }
    sendExecutionResult(work.invocationId(), result);
  }

  private boolean executionCapabilityEnabled(String operation) {
    return switch (operation) {
      case "env.cp" -> supports("file");
      case "env.exec" -> supports("exec");
      case "mcp.list", "mcp.call" -> supports("mcp");
      default -> supports("process.exec") || supports("exec");
    };
  }

  private boolean executionSessionActive() {
    UUID lease = leaseToken();
    stateLock.lock();
    try {
      if (!ready || cleaned || enabled.isEmpty() || !isCurrent() || lease == null) {
        return false;
      }
    } finally {
      stateLock.unlock();
    }
    try {
      return leaseStore.holdsReadyLease(environmentId, lease);
    } catch (RuntimeException error) {
      DaemonFailures.log(DaemonConnectionSession.class, "execution lease verification", error);
      return false;
    }
  }

  private void sendExecutionResult(UUID invocationId, ExecutionResult result) {
    if (!executionSessionActive()) {
      return;
    }
    Envelope response =
        Envelope.newBuilder()
            .setMessageType(MessageType.EXECUTION_RESULT)
            .setEnvironmentId(environmentId.value().toString())
            .setInvocationId(invocationId.toString())
            .setExecutionResult(result)
            .build();
    if (!offer(response)) {
      close();
    }
  }

  private static ExecutionResult executionFailure(ExecutionErrorCode code) {
    return ExecutionResult.newBuilder().setErrorCode(code).build();
  }

  /** 上传申请：invocation 必须属于本连接，额度按当前 settings 计算。 */
  private DaemonTransferCoordinator.PreparedTransfer prepareUploadReserve(Envelope envelope) {
    requireReady();
    ActiveInvocation active = requireRegisteredInvocation(envelope, "resource upload control");
    return transferCoordinator.prepareUploadReserve(
        this, active, envelope.getResourceUploadRequest(), settings().maxOutputBytes());
  }

  /** 上传提交：与申请同理，只接受本连接已登记的 invocation。 */
  private DaemonTransferCoordinator.PreparedTransfer prepareUploadCommit(Envelope envelope) {
    requireReady();
    ActiveInvocation active = requireRegisteredInvocation(envelope, "resource upload control");
    return transferCoordinator.prepareUploadCommit(
        this, active, envelope.getResourceUploadCommit());
  }

  /** 控制消息必须由本连接已登记且仍活跃的 invocation 发出。 */
  private ActiveInvocation requireRegisteredInvocation(Envelope envelope, String purpose) {
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.registeredInvocation(environmentId, invocationId);
    if (active == null) {
      throw new ControlProtocolException(
          purpose + " does not own invocationId: " + envelope.getInvocationId());
    }
    return active;
  }

  private void handleReady(Envelope envelope, List<Runnable> deferred) {
    stateLock.lock();
    try {
      if (ready) {
        throw new ControlProtocolException("READY may only be sent once per connection");
      }
      if (cleaned) {
        throw new ControlProtocolException("route fence lost for environment " + environmentId);
      }
    } finally {
      stateLock.unlock();
    }
    Ready readyMessage = envelope.getReady();
    DaemonHostInfo hostInfo = DaemonProtoMapping.toDomainHostInfo(readyMessage.getHostInfo());
    DaemonReadyMetadata readyMetadata =
        new DaemonReadyMetadata(readyMessage.getDaemonVersion(), hostInfo);
    boolean ok = leaseStore.markReady(environmentId, leaseToken, readyMetadata, timeout());
    if (!ok) {
      throw new ControlProtocolException("route fence lost for environment " + environmentId);
    }
    Optional<EnvironmentConfigSnapshot> latestConfig = lookupConfigOnReady();
    DaemonRuntimeSnapshot readySnapshot =
        DaemonProtoMapping.toDomainSnapshot(readyMessage.getRuntimeStatus());
    stateLock.lock();
    try {
      if (cleaned) {
        throw new ControlProtocolException("route fence lost for environment " + environmentId);
      }
      this.ready = true;
      this.daemonVersion = readyMessage.getDaemonVersion();
      this.daemonOperatingSystem = hostInfo.operatingSystem();
      runtimeStatus.merge(readySnapshot, daemonVersion);
    } finally {
      stateLock.unlock();
    }
    if (latestConfig != null) {
      reconcileEnvironmentConfig(latestConfig.get());
    }
    deferred.add(
        () -> {
          try {
            sessionListener.onEnvironmentReady(environmentId);
          } catch (RuntimeException error) {
            DaemonFailures.log(
                DaemonConnectionSession.class, "environment ready notification", error);
          }
        });
  }

  /**
   * READY 提交后回读可选的最新配置。
   *
   * <p>回读失败不否定 READY：下一次心跳或配置通知会继续对账。返回 {@code null} 表示“回读失败，无需立即应用”；返回空 Optional 表示
   * “已确认不存在”，由调用方按缺失配置处理。
   */
  private Optional<EnvironmentConfigSnapshot> lookupConfigOnReady() {
    Optional<EnvironmentConfigSnapshot> latest;
    try {
      latest = configSource.find(environmentId);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "ready environment config lookup for " + environmentId,
          error);
      return null;
    }
    if (latest.isEmpty()) {
      throw new ControlProtocolException(
          "environment configuration not found for " + environmentId);
    }
    return latest;
  }

  private void handleHeartbeat(Envelope envelope, List<Runnable> deferred) {
    requireBound();
    boolean ok = leaseStore.heartbeat(environmentId, leaseToken, timeout());
    if (!ok) {
      throw new ControlProtocolException("route fence lost for environment " + environmentId);
    }
    DaemonRuntimeSnapshot snapshot =
        DaemonProtoMapping.toDomainSnapshot(envelope.getHeartbeat().getRuntimeStatus());
    boolean statusChanged = applyRuntimeStatus(snapshot);
    boolean currentlyReady = isReady();
    if (statusChanged && currentlyReady) {
      publishRuntimeStatusChanged();
    }
    reconcileEnvironmentConfig();
  }

  private void handleRuntimeStatus(Envelope envelope) {
    requireBound();
    boolean holdsLease;
    try {
      holdsLease =
          isReady()
              ? leaseStore.holdsReadyLease(environmentId, leaseToken)
              : leaseStore.hasActiveLeaseToken(environmentId, leaseToken);
    } catch (RuntimeException error) {
      throw new ControlProtocolException("database unavailable: " + error.getMessage(), error);
    }
    if (!holdsLease) {
      throw new ControlProtocolException("route fence lost for environment " + environmentId);
    }
    boolean statusChanged =
        applyRuntimeStatus(
            DaemonProtoMapping.toDomainSnapshot(envelope.getRuntimeStatus().getRuntimeStatus()));
    if (statusChanged && isReady()) {
      publishRuntimeStatusChanged();
    }
  }

  /** 已结束或从未登记的 invocation 会继续收到迟到回调；墓碑表示该调用已正常收尾，因此只有完全未知才值得排查。 */
  private void logUnknown(String messageType, UUID invocationId) {
    if (!invocationTracker.hasTombstone(environmentId, invocationId)) {
      LOG.log(
          Level.DEBUG,
          "ignoring {0} for unknown invocation {1} on {2}",
          messageType,
          invocationId,
          environmentId);
    }
  }

  private void handleStarted(Envelope envelope) {
    requireReady();
    if (envelope.getStarted().hasReplayed() && !envelope.getStarted().getReplayed()) {
      throw new ControlProtocolException("started.replayed must be true when present");
    }
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.callbackTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("STARTED", invocationId);
    }
  }

  private void handleProgress(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.callbackTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("PROGRESS", invocationId);
      return;
    }
    EnvironmentCapabilityResult result =
        DaemonProtoMapping.toDomainResult(envelope.getProgress().getResult());
    deferred.add(
        () -> {
          if (invocationTracker.isActive(active)) {
            active.listener.onPartial(result);
          }
        });
  }

  private void handleCompleted(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("COMPLETED", invocationId);
      return;
    }
    EnvironmentCapabilityResult result;
    Set<UUID> referenced;
    try {
      result = DaemonProtoMapping.toDomainResult(envelope.getCompleted().getResult());
      referenced = transferCoordinator.requireCompletedUploads(active, result);
    } catch (RuntimeException error) {
      // 调用由墓碑持有：expire 不收尾它，而协议错误会丢弃 deferred，因此回收必须直接排入回调队列。
      reclaimInvalidCompleted(active);
      throw error;
    }
    deferred.add(() -> active.listener.onComplete(result));
    deferred.add(
        () -> transferCoordinator.releaseUnreferencedTransfers(active, referenced, ticketService));
  }

  /** 终态本身违规时的回收：先以结果不确定通知调用方，再释放它名下的上传；两者都在 drain 时于锁外执行。 */
  private void reclaimInvalidCompleted(ActiveInvocation active) {
    callbacks.enqueue(
        List.of(
            () ->
                active.listener.onError(
                    new EnvironmentCapabilitySendUncertainException(
                        "daemon sent an invalid COMPLETED result for "
                            + environmentId
                            + "; capability invocation outcome is uncertain.")),
            () -> transferCoordinator.releaseAllTransfers(active, ticketService)));
  }

  private void handleFailed(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("FAILED", invocationId);
      return;
    }
    String message = envelope.getFailed().getMessage();
    deferred.add(() -> active.listener.onError(new EnvironmentCapabilityFailedException(message)));
    deferred.add(() -> transferCoordinator.releaseAllTransfers(active, ticketService));
  }

  private void handleCancelled(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("CANCELLED", invocationId);
      return;
    }
    String reason = envelope.getCancelled().getReason();
    deferred.add(
        () -> active.listener.onError(new EnvironmentCapabilityCancelledException(reason)));
    deferred.add(() -> transferCoordinator.releaseAllTransfers(active, ticketService));
  }

  private void handleRecoverNotFound(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("RECOVER_NOT_FOUND", invocationId);
      return;
    }
    deferred.add(
        () ->
            active.listener.onError(
                new EnvironmentCapabilitySendUncertainException(
                    "invocation was not found on daemon; capability invocation outcome is uncertain.")));
    deferred.add(() -> transferCoordinator.releaseAllTransfers(active, ticketService));
  }

  private void handleExecutionExited(Envelope envelope, List<Runnable> deferred) {
    requireReady();
    UUID invocationId = parseInvocationId(envelope);
    Optional<ExitConfirmation> confirmation =
        invocationTracker.claimExitConfirmation(environmentId, invocationId, daemonInstanceId);
    if (confirmation.isPresent()) {
      ExitConfirmation claimed = confirmation.get();
      deferred.add(
          () -> {
            try {
              claimed.listener.onExitConfirmed();
            } catch (RuntimeException failure) {
              invocationTracker.completeExitConfirmation(
                  environmentId, invocationId, claimed, false);
              DaemonFailures.log(
                  DaemonConnectionSession.class, "execution exit confirmation", failure);
              return;
            }
            if (invocationTracker.completeExitConfirmation(
                environmentId, invocationId, claimed, true)) {
              sendExecutionExitAck(invocationId);
            }
          });
      return;
    }
    if (invocationTracker.hasDeliveredExitConfirmation(
        environmentId, invocationId, daemonInstanceId)) {
      sendExecutionExitAck(invocationId);
      return;
    }
    if (invocationTracker.isKnown(environmentId, invocationId)) {
      return;
    }
    deferred.add(
        () -> {
          if (invocationTracker.isKnown(environmentId, invocationId)) {
            return;
          }
          try {
            if (exitReceiptLookup.isAcknowledged(environmentId, invocationId)) {
              if (!invocationTracker.isKnown(environmentId, invocationId)) {
                sendExecutionExitAck(invocationId);
              }
              return;
            }
          } catch (RuntimeException failure) {
            DaemonFailures.log(
                DaemonConnectionSession.class, "execution exit receipt lookup", failure);
            return;
          }
          LOG.log(
              Level.DEBUG,
              "ignoring EXECUTION_EXITED without durable receipt for invocation {0} on {1}",
              invocationId,
              environmentId);
        });
  }

  private void sendExecutionExitAck(UUID invocationId) {
    Envelope acknowledgement =
        Envelope.newBuilder()
            .setMessageType(MessageType.EXECUTION_EXIT_ACK)
            .setEnvironmentId(environmentId.value().toString())
            .setInvocationId(invocationId.toString())
            .setExecutionExitAck(ExecutionExitAck.getDefaultInstance())
            .build();
    DaemonOfferResult outcome;
    try {
      outcome = offerResult(acknowledgement);
    } catch (RuntimeException transportFailure) {
      outcome = null;
    }
    if (outcome != DaemonOfferResult.ACCEPTED) {
      close();
    }
  }

  private void handleError(Envelope envelope) {
    LOG.log(
        Level.WARNING, "received error envelope from daemon: " + envelope.getError().getMessage());
  }

  private boolean applyRuntimeStatus(DaemonRuntimeSnapshot snapshot) {
    stateLock.lock();
    try {
      if (cleaned) {
        throw new ControlProtocolException("runtimeStatus arrived after connection closed");
      }
      return runtimeStatus.merge(snapshot, ready ? daemonVersion : null);
    } finally {
      stateLock.unlock();
    }
  }

  private void publishRuntimeStatusChanged() {
    if (!leaseStore.runtimeStatusChanged(environmentId, leaseToken)) {
      throw new ControlProtocolException("route fence lost for environment " + environmentId);
    }
  }

  private void publishCapabilityConfigurationProblems() {
    stateLock.lock();
    try {
      List<DaemonCapabilityConfigurationStatus> capabilityStatuses =
          runtimeStatus()
              .map(snapshot -> snapshot.status().capabilityConfigurations())
              .orElseGet(List::of);
      if (!leaseStore.updateCapabilityConfigurationProblems(
          environmentId, leaseToken, capabilityStatuses)) {
        throw new ControlProtocolException("route fence lost for environment " + environmentId);
      }
    } finally {
      stateLock.unlock();
    }
  }

  private void recoverActiveInvocations() {
    for (ActiveInvocation active : invocationTracker.activeInvocations(environmentId)) {
      DaemonOfferResult outcome;
      stateLock.lock();
      try {
        if (!supports(active.capability)) {
          continue;
        }
        if (active.isTerminal()
            || (!active.isCancelled() && active.deliveredGeneration == generation)
            || active.cancelDeliveredGeneration == generation) {
          continue;
        }
        boolean recover = !active.isCancelled();
        Envelope.Builder envelope =
            Envelope.newBuilder()
                .setMessageType(recover ? MessageType.RECOVER : MessageType.CANCEL)
                .setEnvironmentId(environmentId.value().toString())
                .setInvocationId(active.invocationId.toString());
        if (recover) {
          envelope.setRecover(Recover.getDefaultInstance());
        } else {
          envelope.setCancel(Cancel.getDefaultInstance());
        }
        try {
          outcome = capabilities.offer(envelope.build());
        } catch (RuntimeException transportFailure) {
          outcome = null;
        }
        if (outcome == DaemonOfferResult.ACCEPTED) {
          if (recover) {
            active.deliveredGeneration = generation;
          } else {
            active.noteCancelDelivered(generation);
          }
        }
      } finally {
        stateLock.unlock();
      }
      if (outcome == null
          || outcome == DaemonOfferResult.CLOSED
          || outcome == DaemonOfferResult.BUSY) {
        close();
        return;
      }
    }
  }

  private void resendPendingExitConfirmations(Set<String> selected) {
    List<UUID> pending =
        invocationTracker.pendingExitConfirmations(environmentId, daemonInstanceId, selected);
    for (UUID invocationId : pending) {
      DaemonOfferResult outcome;
      stateLock.lock();
      try {
        if (!ready || cleaned || capabilities == null || !isCurrent()) {
          return;
        }
        Envelope envelope =
            Envelope.newBuilder()
                .setMessageType(MessageType.CANCEL)
                .setEnvironmentId(environmentId.value().toString())
                .setInvocationId(invocationId.toString())
                .setCancel(Cancel.getDefaultInstance())
                .build();
        try {
          outcome = capabilities.offer(envelope);
        } catch (RuntimeException transportFailure) {
          outcome = null;
        }
      } finally {
        stateLock.unlock();
      }
      if (outcome == null
          || outcome == DaemonOfferResult.CLOSED
          || outcome == DaemonOfferResult.BUSY) {
        close();
        return;
      }
    }
  }

  private void handleProtocolError(RuntimeException error) {
    String message =
        error.getMessage() == null ? "invalid daemon protocol message" : error.getMessage();
    Envelope.Builder builder =
        Envelope.newBuilder()
            .setMessageType(MessageType.ERROR)
            .setEnvironmentId(environmentId.value().toString());
    builder.getErrorBuilder().setMessage(message);
    Envelope errorEnvelope = builder.build();
    try {
      if (control.offer(errorEnvelope) == DaemonOfferResult.ACCEPTED) {
        stateLock.lock();
        try {
          closeAfterFlush = true;
        } finally {
          stateLock.unlock();
        }
      }
    } catch (RuntimeException notificationFailure) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "protocol error notification for " + environmentId,
          notificationFailure);
    }
    close();
  }

  private void failCallbackBacklog() {
    List<ActiveInvocation> abandoned = invocationTracker.takeAbandonedInvocations(environmentId);
    if (!abandoned.isEmpty()) {
      List<Runnable> reclaim = new ArrayList<>();
      for (ActiveInvocation active : abandoned) {
        reclaim.add(
            () ->
                active.listener.onError(
                    new EnvironmentCapabilitySendUncertainException(
                        "daemon callback backlog for "
                            + environmentId
                            + " exceeded the per-connection bound; capability invocation outcome"
                            + " is uncertain.")));
        reclaim.add(() -> transferCoordinator.releaseAllTransfers(active, ticketService));
      }
      callbacks.enqueue(reclaim);
    }
    close();
    drainCallbacks(callbacks);
  }

  private void requireBound() {
    stateLock.lock();
    try {
      if (cleaned) {
        throw new ControlProtocolException("daemon connection is already closed");
      }
    } finally {
      stateLock.unlock();
    }
  }

  private record ReceiptExchange(
      EnvOperationReceiptQuery query, CompletableFuture<EnvOperationReceiptResult> result) {}

  Optional<CompletableFuture<EnvOperationReceiptResult>> queryEnvOperationReceipts(
      EnvOperationReceiptQuery query) {
    var envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.ENV_OPERATION_RECEIPT_QUERY)
            .setEnvironmentId(environmentId.value().toString())
            .setEnvOperationReceiptQuery(query)
            .build();
    ControlProtocolCodec.validateBinary(envelope);
    var exchange = new ReceiptExchange(query, new CompletableFuture<>());
    stateLock.lock();
    try {
      if (query.getOperationsList().stream()
              .anyMatch(
                  operation ->
                      !supports(operation.getKind() == EnvOperationKey.Kind.EXEC ? "exec" : "file"))
          || receiptExchange != null
          || !leaseStore.holdsReadyLease(environmentId, leaseToken)) {
        return Optional.empty();
      }
      if (offerResult(envelope) != DaemonOfferResult.ACCEPTED) {
        return Optional.empty();
      }
      receiptExchange = exchange;
    } finally {
      stateLock.unlock();
    }
    exchange
        .result()
        .orTimeout(2, TimeUnit.SECONDS)
        .whenComplete(
            (result, error) -> {
              stateLock.lock();
              try {
                if (receiptExchange == exchange) {
                  receiptExchange = null;
                }
              } finally {
                stateLock.unlock();
              }
            });
    return Optional.of(exchange.result());
  }

  private void handleEnvOperationReceipts(
      EnvOperationReceiptResult result, List<Runnable> deferred) {
    ReceiptExchange exchange;
    stateLock.lock();
    try {
      exchange = receiptExchange;
      if (exchange == null
          || !exchange.query().getRequestId().equals(result.getRequestId())
          || !isCurrent()) {
        return;
      }
      if (!exchange
          .query()
          .getOperationsList()
          .equals(
              result.getReceiptsList().stream().map(EnvOperationReceipt::getOperation).toList())) {
        throw new ControlProtocolException("env operation receipt keys do not match request");
      }
      receiptExchange = null;
    } finally {
      stateLock.unlock();
    }
    deferred.add(() -> exchange.result().complete(result));
  }

  private void requireReady() {
    stateLock.lock();
    try {
      if (!ready || cleaned) {
        throw new ControlProtocolException("READY must precede invocation callbacks");
      }
    } finally {
      stateLock.unlock();
    }
  }

  private void drainCallbacks(DaemonCallbackQueue queue) {
    queue.drain(
        error ->
            DaemonFailures.log(
                DaemonConnectionSession.class, "callback for " + environmentId, error));
  }

  @Override
  public void close() {
    closed();
  }

  @Override
  public void closed() {
    boolean flush;
    ReceiptExchange pendingReceipt;
    stateLock.lock();
    try {
      if (cleaned) {
        return;
      }
      cleaned = true;
      ready = false;
      flush = closeAfterFlush;
      pendingReceipt = receiptExchange;
      receiptExchange = null;
    } finally {
      stateLock.unlock();
    }
    if (pendingReceipt != null) {
      pendingReceipt.result().cancel(false);
    }
    if (grantRegistry != null) {
      grantRegistry.unbind(environmentId, daemonInstanceId, grantSender);
    }
    onClosed.accept(this);
    Throwable leaseFailure = null;
    try {
      leaseStore.release(environmentId, leaseToken);
    } catch (Throwable error) {
      leaseFailure = error;
    }
    Throwable closeFailure = null;
    try {
      if (flush) {
        control.closeAfterFlush();
      } else {
        control.close();
      }
    } catch (Throwable error) {
      closeFailure = error;
    }
    ideCoordinator.failPendingIdeCalls(this);
    localTurnCoordinator.failPending(this);
    DaemonCleanup.of(
            "connection cleanup lease disconnect",
            leaseFailure,
            "connection cleanup transport close",
            closeFailure,
            DaemonConnectionSession::logCleanupFailure)
        .throwIfFailed();
  }

  private Duration timeout() {
    return settings().heartbeatTimeout();
  }

  private EnvironmentServerSettings settings() {
    return Objects.requireNonNull(settingsSupplier.get(), "settings");
  }

  private static Throwable logCleanupFailure(
      String stage, Throwable failure, Throwable firstDiagnosticFailure) {
    try {
      DaemonFailures.log(DaemonConnectionSession.class, stage, failure);
      return firstDiagnosticFailure;
    } catch (Throwable diagnosticFailure) {
      if (firstDiagnosticFailure == null) {
        return diagnosticFailure;
      }
      if (firstDiagnosticFailure != diagnosticFailure) {
        firstDiagnosticFailure.addSuppressed(diagnosticFailure);
      }
      return firstDiagnosticFailure;
    }
  }

  /** invocationId 的必填与 canonical UUID 校验由协议层负责；这里只转换为 UUID。 */
  private static UUID parseInvocationId(Envelope envelope) {
    return UUID.fromString(envelope.getInvocationId());
  }
}
