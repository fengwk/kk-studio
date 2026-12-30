package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityFailedException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 单连接上的调用生命周期消息：开始、进度、完成、失败、取消与恢复未找到；只登记终态回调、通知退出确认与释放上传绑定。
 *
 * <p>调用在会话 {@code gate} 内完成簿记；listener 回调、退出确认与资源释放只在调用方传入的延迟列表中于锁外执行。就绪前置检查由会话分派时完成。
 */
final class DaemonInvocationCallbacks {

  private static final Logger LOG = System.getLogger(DaemonConnectionSession.class.getName());

  private final EnvironmentId environmentId;
  private final String daemonInstanceId;
  private final DaemonInvocationTracker invocationTracker;
  private final DaemonTransferCoordinator transferCoordinator;
  private final DaemonResourceTicketService ticketService;
  private final ExecutionExitReceiptLookup exitReceiptLookup;

  DaemonInvocationCallbacks(
      EnvironmentId environmentId,
      String daemonInstanceId,
      DaemonInvocationTracker invocationTracker,
      DaemonTransferCoordinator transferCoordinator,
      DaemonResourceTicketService ticketService,
      ExecutionExitReceiptLookup exitReceiptLookup) {
    this.environmentId = environmentId;
    this.daemonInstanceId = daemonInstanceId;
    this.invocationTracker = invocationTracker;
    this.transferCoordinator = transferCoordinator;
    this.ticketService = ticketService;
    this.exitReceiptLookup = exitReceiptLookup;
  }

  /** 已结束或从未登记的 invocation 会继续收到迟到回调；墓碑表示该调用已正常收尾，因此只有完全未知才值得排查。 */
  private void logUnknown(String messageType, String invocationId) {
    if (!invocationTracker.hasTombstone(environmentId, invocationId)) {
      LOG.log(
          Level.DEBUG,
          "ignoring {0} for unknown invocation {1} on {2}",
          messageType,
          invocationId,
          environmentId);
    }
  }

  void handleStarted(Envelope envelope) {
    if (envelope.getStarted().hasReplayed() && !envelope.getStarted().getReplayed()) {
      throw new ControlProtocolException("started.replayed must be true when present");
    }
    String invocationId = envelope.getInvocationId();
    ActiveInvocation active = invocationTracker.callbackTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("STARTED", invocationId);
    }
  }

  void handleProgress(Envelope envelope, List<Runnable> deferred) {
    String invocationId = envelope.getInvocationId();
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

  void handleCompleted(Envelope envelope, List<Runnable> deferred, DaemonCallbackQueue callbacks) {
    String invocationId = envelope.getInvocationId();
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("COMPLETED", invocationId);
      return;
    }
    EnvironmentCapabilityResult result;
    Set<Long> referenced;
    try {
      result = DaemonProtoMapping.toDomainResult(envelope.getCompleted().getResult());
      referenced = transferCoordinator.requireCompletedUploads(active, result);
    } catch (RuntimeException error) {
      // 调用由墓碑持有：expire 不收尾它，而协议错误会丢弃 deferred，因此回收必须直接排入回调队列。
      reclaimInvalidCompleted(active, callbacks);
      throw error;
    }
    deferred.add(() -> active.listener.onComplete(result));
    deferred.add(
        () -> transferCoordinator.releaseUnreferencedTransfers(active, referenced, ticketService));
  }

  /** 终态本身违规时的回收：先以结果不确定通知调用方，再释放它名下的上传；两者都在 drain 时于锁外执行。 */
  private void reclaimInvalidCompleted(ActiveInvocation active, DaemonCallbackQueue callbacks) {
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

  void handleFailed(Envelope envelope, List<Runnable> deferred) {
    String invocationId = envelope.getInvocationId();
    ActiveInvocation active = invocationTracker.takeTerminalTarget(environmentId, invocationId);
    if (active == null) {
      logUnknown("FAILED", invocationId);
      return;
    }
    String message = envelope.getFailed().getMessage();
    deferred.add(() -> active.listener.onError(new EnvironmentCapabilityFailedException(message)));
    deferred.add(() -> transferCoordinator.releaseAllTransfers(active, ticketService));
  }

  void handleCancelled(Envelope envelope, List<Runnable> deferred) {
    String invocationId = envelope.getInvocationId();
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

  void handleRecoverNotFound(Envelope envelope, List<Runnable> deferred) {
    String invocationId = envelope.getInvocationId();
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

  void handleExecutionExited(
      Envelope envelope, List<Runnable> deferred, Consumer<String> acknowledge) {
    String invocationId = envelope.getInvocationId();
    Optional<ExitConfirmation> confirmation =
        invocationTracker.claimExitConfirmation(environmentId, invocationId, daemonInstanceId);
    if (confirmation.isPresent()) {
      ExitConfirmation claimed = confirmation.get();
      deferred.add(
          () -> {
            try {
              if (claimed.listener instanceof EnvironmentCapabilityClaimListener listener
                  && !listener.readyToConfirmExit()) {
                // RECOVER replays the terminal frame and exit proof together to the next claim.
                invocationTracker.completeExitConfirmation(
                    environmentId, invocationId, claimed, false);
                return;
              }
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
              acknowledge.accept(invocationId);
            }
          });
      return;
    }
    if (invocationTracker.hasDeliveredExitConfirmation(
        environmentId, invocationId, daemonInstanceId)) {
      acknowledge.accept(invocationId);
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
            if (isExitAcknowledged(invocationId)) {
              if (!invocationTracker.isKnown(environmentId, invocationId)) {
                acknowledge.accept(invocationId);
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

  private boolean isExitAcknowledged(String invocationId) {
    // Internal calls have no durable execution receipt.
    return Uuids.parseCanonicalOrNull(invocationId) == null
        && exitReceiptLookup.isAcknowledged(
            environmentId, DecimalLongs.parsePositive(invocationId, "invocationId"));
  }
}
