package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCallOperations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionExitAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;

/** 入站 gate 只串行化协议派发与回调入队；先 gate 后会话状态锁，回调与执行任务在 gate 外运行。 */
final class DaemonProtocolDispatcher {
  private static final Logger LOG = System.getLogger(DaemonConnectionSession.class.getName());

  private final DaemonConnectionSession session;

  private final ReentrantLock gate = new ReentrantLock();
  private final DaemonCallbackQueue callbacks = new DaemonCallbackQueue();
  private final DaemonCallbackQueue managementCallbacks = new DaemonCallbackQueue();
  private final EnvironmentId environmentId;
  private final String daemonInstanceId;
  private final DaemonControlChannel control;
  private final EnvironmentUpdateListener updateListener;
  private final DaemonResourceTicketService ticketService;
  private final ExecutionCallHandler executionCallHandler;
  private final Executor executionExecutor;
  private final DaemonInvocationTracker invocationTracker;
  private final DaemonTransferCoordinator transferCoordinator;
  private final DaemonIdeCoordinator ideCoordinator;
  private final DaemonLocalTurnCoordinator localTurnCoordinator;
  private final DaemonUpdateCoordinator updateCoordinator;
  private final DaemonInvocationCallbacks invocationCallbacks;
  private final CapabilityConfigurationDelivery capabilityConfig;

  DaemonProtocolDispatcher(
      DaemonConnectionSession session,
      DaemonControlChannel control,
      EnvironmentUpdateListener updateListener,
      DaemonResourceTicketService ticketService,
      ExecutionExitReceiptLookup receipts,
      ExecutionCallHandler executionCallHandler,
      Executor executionExecutor,
      DaemonInvocationTracker invocationTracker,
      DaemonTransferCoordinator transferCoordinator,
      DaemonIdeCoordinator ideCoordinator,
      DaemonLocalTurnCoordinator localTurnCoordinator,
      DaemonUpdateCoordinator updateCoordinator,
      CapabilityConfigurationDelivery capabilityConfig) {
    this.session = session;
    this.environmentId = session.environmentId();
    this.daemonInstanceId = session.daemonInstanceId();
    this.control = control;
    this.capabilityConfig = capabilityConfig;
    this.updateListener = Objects.requireNonNull(updateListener, "updateListener");
    this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
    this.executionCallHandler = executionCallHandler;
    this.executionExecutor = Objects.requireNonNull(executionExecutor, "executionExecutor");
    this.invocationTracker = Objects.requireNonNull(invocationTracker, "invocationTracker");
    this.transferCoordinator = Objects.requireNonNull(transferCoordinator, "transferCoordinator");
    this.ideCoordinator = Objects.requireNonNull(ideCoordinator, "ideCoordinator");
    this.localTurnCoordinator =
        Objects.requireNonNull(localTurnCoordinator, "localTurnCoordinator");
    this.updateCoordinator = Objects.requireNonNull(updateCoordinator, "updateCoordinator");
    this.invocationCallbacks =
        new DaemonInvocationCallbacks(
            this.environmentId,
            this.daemonInstanceId,
            this.invocationTracker,
            this.transferCoordinator,
            this.ticketService,
            receipts);
  }

  void dispatch(Envelope envelope) {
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
              && !environmentId.value().equals(envelope.getEnvironmentId())) {
            throw new ControlProtocolException(
                "envelope environmentId does not match bound connection: "
                    + envelope.getEnvironmentId());
          }
          if (session.selectionApplied() && !admitInvocationCallback(envelope)) {
            return;
          }
          if (requiresReady(envelope.getMessageType())) {
            requireReady();
          }
          switch (envelope.getMessageType()) {
            case READY -> session.handleReady(envelope, deferred);
            case HEARTBEAT -> session.handleHeartbeat(envelope);
            case RUNTIME_STATUS -> session.handleRuntimeStatus(envelope);
            case CAPABILITY_CONFIG_RESULT -> capabilityConfig.handleCapabilityConfigResult(
                envelope.getCapabilityConfigResult(), deferred);
            case STARTED -> invocationCallbacks.handleStarted(envelope);
            case PROGRESS -> invocationCallbacks.handleProgress(envelope, deferred);
            case COMPLETED -> invocationCallbacks.handleCompleted(envelope, deferred, callbacks);
            case FAILED -> invocationCallbacks.handleFailed(envelope, deferred);
            case CANCELLED -> invocationCallbacks.handleCancelled(envelope, deferred);
            case EXECUTION_EXITED -> invocationCallbacks.handleExecutionExited(
                envelope, deferred, this::sendExecutionExitAck);
            case RECOVER_NOT_FOUND -> invocationCallbacks.handleRecoverNotFound(envelope, deferred);
            case RESOURCE_UPLOAD_REQUEST -> prepared = prepareUploadReserve(envelope);
            case RESOURCE_UPLOAD_COMMIT -> prepared = prepareUploadCommit(envelope);
            case UPDATE_RESULT -> {
              updateCoordinator.handleUpdateResult(
                  environmentId, envelope.getUpdateResult(), updateListener, deferred);
            }
            case IDE_RESULT -> {
              String invocationId = envelope.getInvocationId();
              ideCoordinator.handleIdeResult(
                  UUID.fromString(invocationId), envelope.getIdeResult(), session, deferred);
            }
            case GRANT_ACK -> session.acknowledgeGrant(envelope);
            case ENV_OPERATION_RECEIPT_RESULT -> session.receipts.accept(
                envelope.getEnvOperationReceiptResult(), deferred);
            case LOCAL_TURN_RESULT -> localTurnCoordinator.handleResult(
                envelope.getLocalTurnResult(), session, deferred);
            case EXECUTION_CALL -> {
              executionCallWork =
                  new ExecutionCallWork(envelope.getInvocationId(), envelope.getExecutionCall());
            }
            case ERROR -> LOG.log(Level.WARNING, "received error envelope from daemon");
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
        session.close();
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
        if (envelope.getInvocationId().isEmpty()) {
          throw new ControlProtocolException("invocationId is required");
        }
        String original =
            invocationTracker.knownCapability(environmentId, envelope.getInvocationId());
        yield original == null ? session.isCurrent() : session.supports(original);
      }
      default -> true;
    };
  }

  private record ExecutionCallWork(String invocationId, ExecutionCall call) {}

  private void submitExecutionCall(ExecutionCallWork work) {
    try {
      executionExecutor.execute(() -> handleExecutionCall(work));
    } catch (RejectedExecutionException rejected) {
      sendExecutionResult(
          work.invocationId(), executionFailure(ExecutionErrorCode.EXECUTION_UNAVAILABLE));
    }
  }

  private void handleExecutionCall(ExecutionCallWork work) {
    if (!session.executionSessionActive()) {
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
              executionCallHandler.handle(environmentId, work.invocationId(), work.call()),
              "execution call result");
      ControlProtocolCodec.validateBinary(
          Envelope.newBuilder()
              .setMessageType(MessageType.EXECUTION_RESULT)
              .setEnvironmentId(environmentId.value())
              .setInvocationId(work.invocationId())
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
      case "env.cp", "resource.download" -> session.supports("file");
      case "env.exec" -> session.supports("exec");
      default -> ExecutionCallOperations.usesStudioExecutionCapability(operation)
          && (session.supports("process.exec") || session.supports("local-agent"));
    };
  }

  private void sendExecutionResult(String invocationId, ExecutionResult result) {
    if (!session.executionSessionActive()) {
      return;
    }
    Envelope response =
        Envelope.newBuilder()
            .setMessageType(MessageType.EXECUTION_RESULT)
            .setEnvironmentId(environmentId.value())
            .setInvocationId(invocationId)
            .setExecutionResult(result)
            .build();
    if (!session.offer(response)) {
      session.close();
    }
  }

  private static ExecutionResult executionFailure(ExecutionErrorCode code) {
    return ExecutionResult.newBuilder().setErrorCode(code).build();
  }

  /** 上传申请：invocation 必须属于本连接，额度按当前 settings 计算。 */
  private DaemonTransferCoordinator.PreparedTransfer prepareUploadReserve(Envelope envelope) {
    ActiveInvocation active = requireRegisteredInvocation(envelope, "resource upload control");
    return transferCoordinator.prepareUploadReserve(
        session, active, envelope.getResourceUploadRequest(), session.settings().maxOutputBytes());
  }

  /** 上传提交：与申请同理，只接受本连接已登记的 invocation。 */
  private DaemonTransferCoordinator.PreparedTransfer prepareUploadCommit(Envelope envelope) {
    ActiveInvocation active = requireRegisteredInvocation(envelope, "resource upload control");
    return transferCoordinator.prepareUploadCommit(
        session, active, envelope.getResourceUploadCommit());
  }

  /** 控制消息必须由本连接已登记且仍活跃的 invocation 发出。 */
  private ActiveInvocation requireRegisteredInvocation(Envelope envelope, String purpose) {
    String invocationId = envelope.getInvocationId();
    ActiveInvocation active = invocationTracker.registeredInvocation(environmentId, invocationId);
    if (active == null) {
      throw new ControlProtocolException(
          purpose + " does not own invocationId: " + envelope.getInvocationId());
    }
    return active;
  }

  private void sendExecutionExitAck(String invocationId) {
    Envelope acknowledgement =
        Envelope.newBuilder()
            .setMessageType(MessageType.EXECUTION_EXIT_ACK)
            .setEnvironmentId(environmentId.value())
            .setInvocationId(invocationId)
            .setExecutionExitAck(ExecutionExitAck.getDefaultInstance())
            .build();
    DaemonOfferResult outcome;
    try {
      outcome = session.offerResult(acknowledgement);
    } catch (RuntimeException transportFailure) {
      outcome = null;
    }
    if (outcome != DaemonOfferResult.ACCEPTED) {
      session.close();
    }
  }

  private void handleProtocolError(RuntimeException error) {
    Envelope.Builder builder =
        Envelope.newBuilder()
            .setMessageType(MessageType.ERROR)
            .setEnvironmentId(environmentId.value());
    builder.getErrorBuilder().setMessage("daemon protocol processing failed");
    boolean flush = false;
    Envelope errorEnvelope = builder.build();
    try {
      if (control.offer(errorEnvelope) == DaemonOfferResult.ACCEPTED) {
        flush = true;
      }
    } catch (RuntimeException notificationFailure) {
      DaemonFailures.log(
          DaemonConnectionSession.class,
          "protocol error notification for " + environmentId,
          notificationFailure);
    }
    session.close(flush);
    DaemonFailures.log(DaemonConnectionSession.class, "protocol dispatch", error);
  }

  private void failCallbackBacklog() {
    List<ActiveInvocation> abandoned;
    // 接管须先在此锁下关闭旧会话，不能在当前性检查与摘取之间登记新代调用。
    session.stateLock().lock();
    try {
      abandoned =
          session.isReady() && session.isCurrent()
              ? invocationTracker.takeAbandonedInvocations(environmentId)
              : List.of();
    } finally {
      session.stateLock().unlock();
    }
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
      callbacks.enqueueReclaim(reclaim);
    }
    session.close();
    drainCallbacks(callbacks);
  }

  /** 需要会话 READY 才能处理的消息类型；检查在入站分派处统一调用一次。 */
  private static boolean requiresReady(MessageType type) {
    return switch (type) {
      case CAPABILITY_CONFIG_RESULT,
          STARTED,
          PROGRESS,
          COMPLETED,
          FAILED,
          CANCELLED,
          EXECUTION_EXITED,
          RECOVER_NOT_FOUND,
          UPDATE_RESULT,
          IDE_RESULT,
          GRANT_ACK,
          ENV_OPERATION_RECEIPT_RESULT,
          LOCAL_TURN_RESULT,
          EXECUTION_CALL,
          RESOURCE_UPLOAD_REQUEST,
          RESOURCE_UPLOAD_COMMIT -> true;
      default -> false;
    };
  }

  private void requireReady() {
    if (!session.isReady()) {
      throw new ControlProtocolException("READY must precede invocation callbacks");
    }
  }

  private void drainCallbacks(DaemonCallbackQueue queue) {
    queue.drain(
        error ->
            DaemonFailures.log(
                DaemonConnectionSession.class, "callback for " + environmentId, error));
  }
}
