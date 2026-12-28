package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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

import java.time.Duration;
import java.util.List;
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
  /**
   * DurableWork target kinds are limited to 16 characters; occupancy kind remains
   * WORKSPACE_REBUILD.
   */
  public static final String WORK_TYPE = "WS_REBUILD";

  static final Duration INITIAL_DELAY = Duration.ofMinutes(2);
  static final Duration RETRY_DELAY = Duration.ofMinutes(1);
  static final Duration LEASE_DURATION = Duration.ofMinutes(5);

  private record FencedGeneration(UUID newOperationId, UUID sessionId) {}

  private final JdbcClient jdbc;
  private final ChatSpaceThreadOperations threadOperations;
  private final ThreadWorkspaces workspaces;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace hostWorkspace;
  private final DurableWorkStore work;
  private final TransactionTemplate transactions;

  public ChatSpaceRebuildRecovery(
      JdbcClient jdbc,
      PlatformTransactionManager transactionManager,
      NotificationBus notifications,
      ChatSpaceThreadOperations threadOperations,
      ThreadWorkspaces workspaces,
      EnvironmentHostQueries hosts,
      HostWorkspace hostWorkspace) {
    this.jdbc = jdbc;
    this.threadOperations = threadOperations;
    this.workspaces = workspaces;
    this.hosts = hosts;
    this.hostWorkspace = hostWorkspace;
    this.work = new DurableWorkStore(WORK_TYPE, jdbc, transactionManager, notifications);
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Registers the 2-minute recovery deadline in the caller's occupancy transaction. */
  public void register(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Rebuild recovery registration requires an active transaction");
    }
    // Any prior row without live occupancy is orphaned; resetting it prevents an early stale due
    // time.
    work.delete(threadId);
    work.request(threadId, INITIAL_DELAY, null);
  }

  /** Releases occupancy and its recovery Work atomically only while operationId still owns rows. */
  public void releaseOwned(UUID threadId, UUID operationId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(operationId, "operationId");
    transactions.executeWithoutResult(
        status -> {
          // Lock Work before occupancy everywhere to match the recovery worker's lock order.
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
    try {
      work.releasePreservingDue(claim);
    } catch (RuntimeException ignored) {
      // Claim already finished, rescheduled or replaced.
    }
  }

  public void dispatch(WorkClaim claim) {
    FencedGeneration generation;
    try {
      generation = transactions.execute(status -> beginFence(claim));
    } catch (RuntimeException failure) {
      reschedule(claim);
      return;
    }
    if (generation == null) {
      return;
    }

    try {
      Directory directory = workspaces.find(claim.targetId()).orElse(null);
      if (directory == null || !directory.sessionId().equals(generation.sessionId())) {
        // Deleting a Thread cascades its occupancy rows; settle only this exact claimed wake.
        completeUnchanged(claim);
        return;
      }
      HostStamp stamp = hosts.ready(EnvironmentId.of(directory.environmentId())).orElse(null);
      if (stamp == null) {
        reschedule(claim);
        return;
      }
      hostWorkspace.fenceRebuild(new Target(stamp, generation.sessionId(), claim.targetId()));
    } catch (RuntimeException failure) {
      // Offline or failed session barrier: keep both occupancy and Work for another fenced attempt.
      reschedule(claim);
      return;
    }

    try {
      transactions.executeWithoutResult(
          status -> completeFence(claim, generation.newOperationId()));
    } catch (RuntimeException ignored) {
      // Lost claim or concurrent takeover: never release outside the ownership guard.
    }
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
    UUID oldOperationId = threadOperations.rebuildOperationAt(claim.targetId());
    if (oldOperationId == null) {
      work.finishUnchangedClaim(claim, null);
      return null;
    }
    UUID newOperationId = UUID.randomUUID();
    if (threadOperations.reassign(oldOperationId, newOperationId) == 0) {
      work.finishUnchangedClaim(claim, null);
      return null;
    }
    UUID sessionId =
        jdbc.sql("select session_id from harness_thread where id = :thread")
            .param("thread", claim.targetId())
            .query(UUID.class)
            .optional()
            .orElseThrow(() -> new IllegalStateException("Occupied Thread disappeared"));
    return new FencedGeneration(newOperationId, sessionId);
  }

  private void completeFence(WorkClaim claim, UUID newOperationId) {
    Optional<DurableWork> locked = work.lockClaimed(claim);
    if (locked.isEmpty() || locked.get().wakeVersion() != claim.claimedWakeVersion()) {
      return;
    }
    List<UUID> remaining = threadOperations.threadIdsOf(newOperationId);
    if (!remaining.isEmpty()) {
      threadOperations.release(newOperationId);
    }
    work.finishUnchangedClaim(claim, null);
  }

  private void completeUnchanged(WorkClaim claim) {
    try {
      transactions.executeWithoutResult(status -> work.finishUnchangedClaim(claim, null));
    } catch (RuntimeException ignored) {
      // Lost claim: a newer owner controls the Work row.
    }
  }

  private void reschedule(WorkClaim claim) {
    try {
      work.reschedule(claim, RETRY_DELAY);
    } catch (RuntimeException ignored) {
      // Lost/expired claim stays for the next eligible claimer.
    }
  }
}
