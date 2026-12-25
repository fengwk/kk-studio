package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfigResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvironmentConfig;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * 单连接的能力配置下发：权威配置回读、ENVIRONMENT_CONFIG 与 CAPABILITY_CONFIG 发送、回执簿记、缺失配置与问题发布。
 *
 * <p>全部状态读写都在会话 stateLock 内完成（构造传入，共用同一把锁）；需要会话收尾的路径返回 {@link Outcome}，由会话在锁外关闭连接。
 */
final class CapabilityConfigurationDelivery {

  /** 一次下发路径对会话收尾的要求。 */
  enum Outcome {
    OK,
    CLOSE,
    CLOSE_AFTER_FLUSH
  }

  private final ReentrantLock stateLock;
  private final EnvironmentId environmentId;
  private final UUID leaseToken;
  private final DaemonControlChannel control;
  private final EnvironmentConfigSource configSource;
  private final DaemonLeaseStore leaseStore;
  private final NegotiatedCapabilities negotiated;
  private final DaemonRuntimeStatusMerger runtimeStatus;
  private final BooleanSupplier currentSession;
  private final Map<String, CapabilityConfigurationState> capabilityConfigurationStates =
      new HashMap<>();
  private long lastSentVersion = -1L;
  private EnvironmentConfigSnapshot lastSentConfig;
  private boolean closed;

  CapabilityConfigurationDelivery(
      ReentrantLock stateLock,
      EnvironmentId environmentId,
      UUID leaseToken,
      DaemonControlChannel control,
      EnvironmentConfigSource configSource,
      DaemonLeaseStore leaseStore,
      NegotiatedCapabilities negotiated,
      DaemonRuntimeStatusMerger runtimeStatus,
      BooleanSupplier currentSession) {
    this.stateLock = stateLock;
    this.environmentId = environmentId;
    this.leaseToken = leaseToken;
    this.control = control;
    this.configSource = configSource;
    this.leaseStore = leaseStore;
    this.negotiated = negotiated;
    this.runtimeStatus = runtimeStatus;
    this.currentSession = currentSession;
  }

  /** 会话关闭后不再下发配置；状态簿记保留供运行快照读取。 */
  void markClosed() {
    stateLock.lock();
    try {
      closed = true;
    } finally {
      stateLock.unlock();
    }
  }

  EnvironmentConfigSnapshot lastSentConfig() {
    stateLock.lock();
    try {
      return lastSentConfig;
    } finally {
      stateLock.unlock();
    }
  }

  /** 初始控制流：SETTINGS 之后立即下发当前完整卡片配置；缺失卡片明确报错并关闭。 */
  Outcome sendInitialEnvironmentConfig() {
    Optional<EnvironmentConfigSnapshot> snapshot;
    try {
      snapshot = configSource.find(environmentId);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "initial environment config lookup for " + environmentId,
          error);
      return Outcome.OK;
    }
    if (snapshot.isEmpty()) {
      return failMissingEnvironmentConfig();
    }
    return reconcileEnvironmentConfig(snapshot.get());
  }

  /** 心跳或通知触发的权威配置回读；查询失败保留当前连接，由下一次心跳/通知继续对账。 */
  Outcome reconcileEnvironmentConfig() {
    Optional<EnvironmentConfigSnapshot> snapshot;
    try {
      snapshot = configSource.find(environmentId);
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class, "environment config lookup for " + environmentId, error);
      return Outcome.OK;
    }
    if (snapshot.isEmpty()) {
      return failMissingEnvironmentConfig();
    }
    return reconcileEnvironmentConfig(snapshot.get());
  }

  Outcome reconcileEnvironmentConfig(EnvironmentConfigSnapshot snapshot) {
    boolean closeAfterDeliveryFailure = false;
    stateLock.lock();
    try {
      if (closed || snapshot.version() <= lastSentVersion) {
        return Outcome.OK;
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
      return Outcome.CLOSE;
    }
    return sendCapabilityConfigs(snapshot);
  }

  /** 配置下发阶段的固定短语；只含实体标识与协议版本号，不放异常正文或配置值。 */
  private String configStage(EnvironmentConfigSnapshot snapshot) {
    return "environment config version " + snapshot.version() + " delivery";
  }

  /**
   * 向已选能力通道逐能力下发配置。
   *
   * @return 无需处理为 {@link Outcome#OK}；投递失败为 {@link Outcome#CLOSE}（调用方在锁外关闭）
   */
  Outcome sendCapabilityConfigs(EnvironmentConfigSnapshot snapshot) {
    if (snapshot == null) {
      return Outcome.OK;
    }
    boolean failed = false;
    boolean statusesChanged = false;
    stateLock.lock();
    try {
      DaemonControlChannel channel = negotiated.channel();
      if (!negotiated.selectionApplied()
          || closed
          || channel == null
          || !currentSession.getAsBoolean()
          || snapshot.version() != lastSentVersion) {
        return Outcome.OK;
      }
      Set<String> configured = new HashSet<>();
      for (String capability : snapshot.capabilityConfigs().keySet()) {
        if (negotiated.enabled().contains(capability)) {
          configured.add(capability);
        }
      }
      Set<String> previousCapabilities = Set.copyOf(capabilityConfigurationStates.keySet());
      capabilityConfigurationStates.keySet().retainAll(configured);
      for (String capability : configured.stream().sorted().toList()) {
        CapabilityConfigurationState state =
            capabilityConfigurationStates.computeIfAbsent(
                capability, ignored -> new CapabilityConfigurationState());
        if (!state.needsDelivery(snapshot.version())) {
          continue;
        }
        state.markOutstanding(snapshot.version());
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
          if (channel.offer(envelope) != DaemonOfferResult.ACCEPTED) {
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
      return Outcome.CLOSE;
    }
    if (statusesChanged) {
      publishCapabilityConfigurationProblems();
    }
    return Outcome.OK;
  }

  void handleCapabilityConfigResult(CapabilityConfigResult result, List<Runnable> deferred) {
    boolean changed = false;
    stateLock.lock();
    try {
      if (!negotiated.selectionApplied()) {
        throw new ControlProtocolException("capability config result preceded Applied");
      }
      if (!negotiated.enabled().contains(result.getCapability())) {
        return;
      }
      CapabilityConfigurationState state =
          capabilityConfigurationStates.get(result.getCapability());
      changed = state != null && state.receive(result);
    } finally {
      stateLock.unlock();
    }
    if (changed) {
      deferred.add(this::publishCapabilityConfigurationProblems);
    }
  }

  private Outcome failMissingEnvironmentConfig() {
    Envelope.Builder builder =
        Envelope.newBuilder()
            .setMessageType(MessageType.ERROR)
            .setEnvironmentId(environmentId.value().toString());
    builder.getErrorBuilder().setMessage("environment configuration not found");
    boolean flushed = false;
    try {
      if (control.offer(builder.build()) == DaemonOfferResult.ACCEPTED) {
        flushed = true;
      }
    } catch (RuntimeException error) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "missing environment configuration notification for " + environmentId,
          error);
    }
    return flushed ? Outcome.CLOSE_AFTER_FLUSH : Outcome.CLOSE;
  }

  /** 逐能力配置状态，按能力名排序；调用方持有 stateLock。 */
  private List<DaemonCapabilityConfigurationStatus> capabilityStatuses() {
    return capabilityConfigurationStates.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(entry -> entry.getValue().status(entry.getKey()))
        .toList();
  }

  private void publishCapabilityConfigurationProblems() {
    stateLock.lock();
    try {
      List<DaemonCapabilityConfigurationStatus> capabilityStatuses =
          runtimeStatus.current() == null ? List.of() : capabilityStatuses();
      if (!leaseStore.updateCapabilityConfigurationProblems(
          environmentId, leaseToken, capabilityStatuses)) {
        throw new ControlProtocolException("route fence lost for environment " + environmentId);
      }
    } finally {
      stateLock.unlock();
    }
  }
}
