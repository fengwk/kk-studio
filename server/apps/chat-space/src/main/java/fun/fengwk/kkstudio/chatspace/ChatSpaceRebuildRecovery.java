package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Target;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.work.DurableWork;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable expiry recovery for interrupted workspace rebuilds. Recovery never reruns rebuild: it
 * takes over the original occupancy generation under a valid Work claim, fences the host session,
 * and only then releases the replacement generation and finishes Work.
 */
@Service
public class ChatSpaceRebuildRecovery {
  private static final Logger LOGGER = System.getLogger(ChatSpaceRebuildRecovery.class.getName());

  /**
   * DurableWork target kinds are limited to 16 characters; occupancy kind remains
   * WORKSPACE_REBUILD.
   */
  public static final String WORK_TYPE = "WS_REBUILD";

  static final Duration INITIAL_DELAY = Duration.ofMinutes(2);
  static final Duration RETRY_DELAY = Duration.ofMinutes(1);
  static final Duration LEASE_DURATION = Duration.ofMinutes(5);

  private record FencedGeneration(Long newOperationId, Long sessionId, Long environmentId) {}

  private final ChatSpaceThreadOperations threadOperations;
  private final ThreadWorkspaces workspaces;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace hostWorkspace;
  private final DurableWorkStore work;
  private final TransactionTemplate transactions;

  private final IdGenerator ids;

  public ChatSpaceRebuildRecovery(
      JdbcClient jdbc,
      PlatformTransactionManager transactionManager,
      NotificationBus notifications,
      ChatSpaceThreadOperations threadOperations,
      ThreadWorkspaces workspaces,
      EnvironmentHostQueries hosts,
      HostWorkspace hostWorkspace,
      IdGenerator ids) {
    this.ids = ids;
    this.threadOperations = threadOperations;
    this.workspaces = workspaces;
    this.hosts = hosts;
    this.hostWorkspace = hostWorkspace;
    this.work =
        new DurableWorkStore(
            WORK_TYPE,
            Objects.requireNonNull(jdbc, "jdbc"),
            Objects.requireNonNull(transactionManager, "transactionManager"),
            notifications);
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Registers the 2-minute recovery deadline in the caller's occupancy transaction. */
  public void register(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Rebuild recovery registration requires an active transaction");
    }
    work.delete(threadId);
    work.request(threadId, INITIAL_DELAY, null);
  }

  /** Releases occupancy and its recovery Work atomically only while operationId still owns rows. */
  public void releaseOwned(Long threadId, Long operationId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(operationId, "operationId");
    transactions.executeWithoutResult(
        status -> {
          work.lock(threadId);
          if (threadOperations.release(operationId) > 0) {
            work.delete(threadId);
          }
        });
  }

  public Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), LEASE_DURATION);
  }

  public void returnUnstarted(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  public void dispatch(WorkClaim claim) {
    FencedGeneration generation = transactions.execute(status -> beginFence(claim));
    if (generation == null) {
      return;
    }

    HostStamp stamp = hosts.ready(EnvironmentId.of(generation.environmentId())).orElse(null);
    if (stamp == null) {
      LOGGER.log(Level.WARNING, "Rebuild recovery deferred: kind=host_offline");
      reschedule(claim);
      return;
    }
    try {
      hostWorkspace.fenceRebuild(new Target(stamp, generation.sessionId(), claim.targetId()));
    } catch (DomainException failure) {
      LOGGER.log(
          Level.WARNING,
          "Rebuild recovery deferred: kind=host_barrier code=" + failure.code().code());
      reschedule(claim);
      return;
    }

    transactions.executeWithoutResult(
        status -> {
          Optional<DurableWork> locked = work.lockClaimed(claim);
          if (locked.isEmpty() || locked.get().wakeVersion() != claim.claimedWakeVersion()) {
            return;
          }
          threadOperations.release(generation.newOperationId());
          work.finishUnchangedClaim(claim, null);
        });
  }

  private FencedGeneration beginFence(WorkClaim claim) {
    Optional<DurableWork> locked = work.lockClaimed(claim);
    if (locked.isEmpty()) {
      return null;
    }
    if (locked.get().wakeVersion() != claim.claimedWakeVersion()) {
      work.release(claim);
      return null;
    }
    Long oldOperationId = threadOperations.rebuildOperationAt(claim.targetId());
    if (oldOperationId == null) {
      work.finishUnchangedClaim(claim, null);
      return null;
    }
    Directory directory = workspaces.find(claim.targetId()).orElse(null);
    if (directory == null) {
      // Occupancy still exists: keep ownership and retry later rather than abandoning Work.
      LOGGER.log(Level.WARNING, "Rebuild recovery deferred: kind=directory_missing");
      work.reschedule(claim, RETRY_DELAY);
      return null;
    }
    Long newOperationId = ids.nextId();
    if (threadOperations.reassign(oldOperationId, newOperationId) == 0) {
      work.reschedule(claim, RETRY_DELAY);
      return null;
    }
    return new FencedGeneration(newOperationId, directory.sessionId(), directory.environmentId());
  }

  private void reschedule(WorkClaim claim) {
    transactions.executeWithoutResult(
        status -> {
          Optional<DurableWork> locked = work.lockClaimed(claim);
          if (locked.isEmpty() || locked.get().wakeVersion() != claim.claimedWakeVersion()) {
            return;
          }
          work.reschedule(claim, RETRY_DELAY);
        });
  }
}
