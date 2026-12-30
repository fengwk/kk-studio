package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 单节点环境准入：按环境分段锁串行化租约认领、待办票据替换、放弃、路由撤销与关停排空；会话索引仍由环境服务器持有。
 *
 * <p>每个环境的分段锁保护待办准入与租约绑定，不保护会话索引；锁内会访问租约数据库与关闭旧传输，但按环境分段。
 */
final class DaemonAdmissionCoordinator {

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
  private final Supplier<EnvironmentServerSettings> settingsSupplier;
  private final DaemonInvocationTracker invocationTracker;
  private final DaemonTransferCoordinator transferCoordinator;
  private final DaemonResourceTicketService ticketService;
  private final Function<EnvironmentId, DaemonConnectionSession> currentSession;
  private final Map<EnvironmentId, AdmissionState> admissions = new ConcurrentHashMap<>();
  private final ReentrantLock[] admissionLocks = new ReentrantLock[64];
  private volatile boolean draining;

  DaemonAdmissionCoordinator(
      DaemonLeaseStore leaseStore,
      Supplier<EnvironmentServerSettings> settingsSupplier,
      DaemonInvocationTracker invocationTracker,
      DaemonTransferCoordinator transferCoordinator,
      DaemonResourceTicketService ticketService,
      Function<EnvironmentId, DaemonConnectionSession> currentSession) {
    this.leaseStore = leaseStore;
    this.settingsSupplier = settingsSupplier;
    this.invocationTracker = invocationTracker;
    this.transferCoordinator = transferCoordinator;
    this.ticketService = ticketService;
    this.currentSession = currentSession;
    for (int i = 0; i < admissionLocks.length; i++) {
      admissionLocks[i] = new ReentrantLock();
    }
  }

  DaemonAdmission admit(DaemonRegistration registration, Runnable closeTransport) {
    EnvironmentId environmentId = registration.environmentId();
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      if (draining) {
        return new DaemonAdmission.RetryLater();
      }
      return admitLocked(registration, closeTransport);
    } finally {
      lock.unlock();
    }
  }

  void abandon(DaemonAdmission.Admitted admitted) {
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

  /** 在准入锁内消费待办票据并调用登记器；服务器关停中时释放待办准入并拒绝打开。 */
  DaemonConnectionSession open(
      DaemonAdmission.Admitted admitted,
      Function<UUID, DaemonConnectionSession> sessionRegistration) {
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
      session = draining ? null : sessionRegistration.apply(pending.leaseToken());
    } finally {
      lock.unlock();
    }
    if (session == null) {
      closePendingAdmission(environmentId, pending);
      throw new IllegalStateException("daemon server is draining");
    }
    return session;
  }

  /** Close local pending/open routes whose database lease token has been fenced. */
  void revokeInvalidRoutes(Iterable<EnvironmentId> environmentIds) {
    for (EnvironmentId environmentId : environmentIds) {
      revokeInvalidRoute(environmentId);
    }
  }

  /** LISTEN resync: recheck all local active and pending route tokens. */
  void resyncInvalidRoutes(Iterable<EnvironmentId> openEnvironmentIds) {
    var current = new HashSet<EnvironmentId>();
    for (EnvironmentId environmentId : openEnvironmentIds) {
      current.add(environmentId);
    }
    current.addAll(admissions.keySet());
    revokeInvalidRoutes(current);
  }

  /** Close both pending and opened connections after the card is deleted. */
  void environmentDeleted(EnvironmentId environmentId) {
    ReentrantLock lock = admissionLock(environmentId);
    lock.lock();
    try {
      AdmissionState state = admissions.remove(environmentId);
      if (state != null && state.pending != null) {
        state.pending.closeTransport().run();
        leaseStore.release(environmentId, state.pending.leaseToken());
      }
      DaemonConnectionSession session = currentSession.apply(environmentId);
      if (session != null) {
        session.close();
      }
    } finally {
      lock.unlock();
    }
  }

  boolean isDraining() {
    return draining;
  }

  void beginDrain() {
    draining = true;
  }

  /** 等待已通过 draining 检查的准入和会话登记完成，避免漏扫新加的环境。 */
  void awaitAdmissionLocks() {
    for (ReentrantLock lock : admissionLocks) {
      lock.lock();
      lock.unlock();
    }
  }

  void drainPendingAdmissions() {
    for (EnvironmentId environmentId : admissions.keySet()) {
      PendingAdmission pending = takePendingAdmission(environmentId);
      if (pending != null) {
        closePendingAdmission(environmentId, pending);
      }
    }
  }

  void releaseLease(EnvironmentId environmentId, UUID leaseToken) {
    try {
      leaseStore.release(environmentId, leaseToken);
    } catch (RuntimeException error) {
      DaemonFailures.log(EnvironmentDaemonServer.class, "lease release", error);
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
            Objects.requireNonNull(settingsSupplier.get(), "settings").heartbeatTimeout());
    return switch (bind) {
      case LeaseBindResult.Rejected rejected -> new DaemonAdmission.Rejected();
      case LeaseBindResult.RetryLater ignored -> new DaemonAdmission.RetryLater();
      case LeaseBindResult.Acquired acquired -> {
        AdmissionState state =
            admissions.computeIfAbsent(environmentId, ignored -> new AdmissionState());
        PendingAdmission old = state.pending;
        state.pending = null;
        try {
          if (old != null) {
            old.closeTransport().run();
          }
          DaemonConnectionSession previous = currentSession.apply(environmentId);
          if (previous != null) {
            previous.close();
          }
        } catch (RuntimeException | Error failure) {
          releaseLease(environmentId, acquired.leaseToken());
          throw failure;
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
      DaemonConnectionSession session = currentSession.apply(environmentId);
      if (session != null && !leaseStore.hasActiveLeaseToken(environmentId, session.leaseToken())) {
        session.close();
      }
    } finally {
      lock.unlock();
    }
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
    releaseLease(environmentId, pending.leaseToken());
    try {
      pending.closeTransport().run();
    } catch (RuntimeException error) {
      DaemonFailures.log(EnvironmentDaemonServer.class, "pending transport close", error);
    }
  }
}
