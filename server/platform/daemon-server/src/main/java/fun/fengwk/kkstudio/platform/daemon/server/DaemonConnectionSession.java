package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeSnapshot;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.Cancel;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.protocol.Ready;
import fun.fengwk.kkstudio.platform.daemon.protocol.Recover;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 连接生命周期的唯一所有者；状态锁内提交变更，锁外通知与清理。 */
final class DaemonConnectionSession implements DaemonSession {

  private final ReentrantLock stateLock = new ReentrantLock();
  final DaemonReceiptRequests receipts = new DaemonReceiptRequests(this);
  private final DaemonProtocolDispatcher dispatcher;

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
  private final Supplier<EnvironmentServerSettings> settingsSupplier;
  private final Predicate<DaemonConnectionSession> isCurrentSession;
  private final DaemonInvocationTracker invocationTracker;
  private final DaemonIdeCoordinator ideCoordinator;
  private final DaemonLocalTurnCoordinator localTurnCoordinator;
  private final Consumer<DaemonConnectionSession> onClosed;
  private DaemonGrantRegistry grantRegistry;
  private DaemonGrantRegistry.Sender grantSender;

  private boolean ready;
  private boolean cleaned;
  private String daemonVersion;
  private DaemonOperatingSystem daemonOperatingSystem;
  private final DaemonRuntimeStatusMerger runtimeStatus = new DaemonRuntimeStatusMerger();
  private final NegotiatedCapabilities negotiated = new NegotiatedCapabilities();
  private final CapabilityConfigurationDelivery capabilityConfig;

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
    this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
    this.isCurrentSession = Objects.requireNonNull(isCurrentSession, "isCurrentSession");
    this.invocationTracker = Objects.requireNonNull(invocationTracker, "invocationTracker");
    this.ideCoordinator = Objects.requireNonNull(ideCoordinator, "ideCoordinator");
    this.localTurnCoordinator =
        Objects.requireNonNull(localTurnCoordinator, "localTurnCoordinator");
    this.capabilityConfig =
        new CapabilityConfigurationDelivery(
            stateLock,
            environmentId,
            leaseToken,
            control,
            configSource,
            leaseStore,
            negotiated,
            runtimeStatus,
            this::isCurrent);
    this.dispatcher =
        new DaemonProtocolDispatcher(
            this,
            control,
            updateListener,
            ticketService,
            Objects.requireNonNull(exitReceiptLookup, "exitReceiptLookup"),
            executionCallHandler,
            executionExecutor,
            invocationTracker,
            transferCoordinator,
            ideCoordinator,
            localTurnCoordinator,
            updateCoordinator,
            capabilityConfig);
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
    return leaseToken;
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
      if (!ready || cleaned || negotiated.selectionApplied() || !isCurrent()) {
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
      negotiated.apply(capabilityChannel, enabledCapabilities);
    } finally {
      stateLock.unlock();
    }
    applyDeliveryOutcome(capabilityConfig.sendCapabilityConfigs(capabilityConfig.lastSentConfig()));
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
    CompletableFuture<EnvOperationReceiptResult> pendingReceipt;
    stateLock.lock();
    try {
      if (!negotiated.matches(channel)) {
        return;
      }
      try {
        leaseStore.clearNegotiatedCapabilities(environmentId, leaseToken);
      } catch (RuntimeException error) {
        DaemonFailures.log(
            DaemonConnectionSession.class, "negotiated capabilities clearing", error);
      }
      negotiated.clear();
      pendingReceipt = receipts.detach();
    } finally {
      stateLock.unlock();
    }
    if (pendingReceipt != null) {
      pendingReceipt.cancel(false);
    }
    ideCoordinator.failPendingIdeCalls(this);
    localTurnCoordinator.failPending(this);
  }

  void bindGrantRegistry(DaemonGrantRegistry registry) {
    grantRegistry = Objects.requireNonNull(registry, "registry");
    grantSender = this::offerResult;
    registry.bind(environmentId, daemonInstanceId, grantSender);
  }

  void acknowledgeGrant(Envelope envelope) {
    if (grantRegistry == null) {
      throw new ControlProtocolException("grant registry is not bound");
    }
    grantRegistry.acknowledge(
        environmentId, daemonInstanceId, grantSender, envelope.getGrantAck().getSequence());
  }

  NegotiatedCapabilities.CapabilityState capabilityState(String capability) {
    stateLock.lock();
    try {
      if (!ready || cleaned || !isCurrent()) {
        return NegotiatedCapabilities.CapabilityState.UNAVAILABLE;
      }
      return negotiated.state(capability);
    } finally {
      stateLock.unlock();
    }
  }

  @Override
  public boolean supports(String capability) {
    return capabilityState(capability) == NegotiatedCapabilities.CapabilityState.ENABLED;
  }

  boolean selectionApplied() {
    stateLock.lock();
    try {
      return negotiated.selectionApplied();
    } finally {
      stateLock.unlock();
    }
  }

  boolean executionSessionActive() {
    stateLock.lock();
    try {
      if (!ready || cleaned || negotiated.enabled().isEmpty() || !isCurrent()) {
        return false;
      }
    } finally {
      stateLock.unlock();
    }
    try {
      return leaseStore.holdsReadyLease(environmentId, leaseToken);
    } catch (RuntimeException error) {
      DaemonFailures.log(DaemonConnectionSession.class, "execution lease verification", error);
      return false;
    }
  }

  private Set<String> enabledSnapshot() {
    stateLock.lock();
    try {
      return negotiated.enabled();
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
      return Optional.ofNullable(runtimeStatus.current());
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
    boolean closeOnExit = false;
    Throwable sendFailure = null;
    stateLock.lock();
    try {
      if (cleaned) {
        return DaemonOfferResult.CLOSED;
      }
      DaemonControlChannel channel =
          ControlProtocolCodec.isManagement(envelope.getMessageType())
              ? control
              : negotiated.channel();
      if (channel == null) {
        return DaemonOfferResult.CLOSED;
      }
      // 同代取消只尝试一次；同步抛错与拒收一样，需要断开后由新代际补投。
      closeOnExit = envelope.getMessageType() == MessageType.CANCEL;
      DaemonOfferResult outcome = channel.offer(envelope);
      closeOnExit &= outcome == DaemonOfferResult.BUSY || outcome == DaemonOfferResult.CLOSED;
      return outcome;
    } catch (RuntimeException | Error failure) {
      sendFailure = failure;
      throw failure;
    } finally {
      stateLock.unlock();
      if (closeOnExit) {
        closeAfterFailedCancel(sendFailure);
      }
    }
  }

  private void closeAfterFailedCancel(Throwable sendFailure) {
    try {
      close();
    } catch (RuntimeException | Error closeFailure) {
      if (sendFailure == null) {
        throw closeFailure;
      }
      if (closeFailure instanceof Error && !(sendFailure instanceof Error)) {
        closeFailure.addSuppressed(sendFailure);
        throw closeFailure;
      }
      if (sendFailure != closeFailure) {
        sendFailure.addSuppressed(closeFailure);
      }
    }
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
    applyDeliveryOutcome(capabilityConfig.sendInitialEnvironmentConfig());
  }

  /** 心跳或通知触发的权威配置回读；查询失败保留当前连接，由下一次心跳/通知继续对账。 */
  void reconcileEnvironmentConfig() {
    applyDeliveryOutcome(capabilityConfig.reconcileEnvironmentConfig());
  }

  private void reconcileEnvironmentConfig(EnvironmentConfigSnapshot snapshot) {
    applyDeliveryOutcome(capabilityConfig.reconcileEnvironmentConfig(snapshot));
  }

  private void applyDeliveryOutcome(CapabilityConfigurationDelivery.Outcome outcome) {
    if (outcome == CapabilityConfigurationDelivery.Outcome.CLOSE_AFTER_FLUSH) {
      close(true);
    } else if (outcome == CapabilityConfigurationDelivery.Outcome.CLOSE) {
      close();
    }
  }

  @Override
  public void receive(Envelope envelope) {
    dispatcher.dispatch(envelope);
  }

  void handleReady(Envelope envelope, List<Runnable> deferred) {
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

  void handleHeartbeat(Envelope envelope) {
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

  void handleRuntimeStatus(Envelope envelope) {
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
                .setEnvironmentId(environmentId.value())
                .setInvocationId(active.invocationId);
        if (recover) {
          envelope.setRecover(Recover.getDefaultInstance());
        } else {
          envelope.setCancel(Cancel.getDefaultInstance());
        }
        try {
          outcome = negotiated.channel().offer(envelope.build());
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
    List<String> pending =
        invocationTracker.pendingExitConfirmations(environmentId, daemonInstanceId, selected);
    for (String invocationId : pending) {
      DaemonOfferResult outcome;
      stateLock.lock();
      try {
        if (!ready || cleaned || negotiated.channel() == null || !isCurrent()) {
          return;
        }
        Envelope envelope =
            Envelope.newBuilder()
                .setMessageType(MessageType.CANCEL)
                .setEnvironmentId(environmentId.value())
                .setInvocationId(invocationId)
                .setCancel(Cancel.getDefaultInstance())
                .build();
        try {
          outcome = negotiated.channel().offer(envelope);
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

  Optional<CompletableFuture<EnvOperationReceiptResult>> queryEnvOperationReceipts(
      EnvOperationReceiptQuery query) {
    var envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.ENV_OPERATION_RECEIPT_QUERY)
            .setEnvironmentId(environmentId.value())
            .setEnvOperationReceiptQuery(query)
            .build();
    ControlProtocolCodec.validateBinary(envelope);
    stateLock.lock();
    try {
      if (query.getOperationsList().stream()
              .anyMatch(
                  operation ->
                      !supports(operation.getKind() == EnvOperationKey.Kind.EXEC ? "exec" : "file"))
          || receipts.pending()
          || !leaseStore.holdsReadyLease(environmentId, leaseToken)) {
        return Optional.empty();
      }
      if (offerResult(envelope) != DaemonOfferResult.ACCEPTED) {
        return Optional.empty();
      }
      return Optional.of(receipts.await(query));
    } finally {
      stateLock.unlock();
    }
  }

  @Override
  public void close() {
    close(false);
  }

  @Override
  public void closed() {
    close(false);
  }

  void close(boolean flush) {
    DaemonConnectionCleanup cleanup;
    stateLock.lock();
    try {
      if (cleaned) {
        return;
      }
      cleaned = true;
      ready = false;
      capabilityConfig.markClosed();
      cleanup =
          new DaemonConnectionCleanup(
              this,
              flush,
              receipts.detach(),
              grantRegistry,
              grantSender,
              onClosed,
              leaseStore,
              control,
              ideCoordinator,
              localTurnCoordinator);
    } finally {
      stateLock.unlock();
    }
    cleanup.run();
  }

  private Duration timeout() {
    return settings().heartbeatTimeout();
  }

  EnvironmentServerSettings settings() {
    return Objects.requireNonNull(settingsSupplier.get(), "settings");
  }
}
