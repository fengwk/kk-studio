package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits.Admission;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessLocks.LockKey;
import fun.fengwk.kkstudio.harness.spi.store.ShellJobStore;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

final class InMemoryShellJobStore implements ShellJobStore {
  private final InMemoryHarnessTransaction tx;

  InMemoryShellJobStore(InMemoryHarnessTransaction tx) {
    this.tx = tx;
  }

  public Admission insert(ShellJob job) {
    tx.checkOpen();
    Objects.requireNonNull(job, "job");
    tx.locks().requireLocked(LockKey.thread(job.threadId()));
    if (job.status() != ShellJobStatus.READY
        || job.cancelReason() != null
        || job.deliveryCommandSequence() != null
        || tx.state().shellJobs.containsKey(job.id())) {
      throw new IllegalArgumentException("new shell job must be a unique, uncancelled READY job");
    }
    var thread = tx.threads().find(job.threadId()).orElseThrow();
    var entry = tx.entries().find(job.turnStartEntryId()).orElseThrow();
    if (!(entry.payload() instanceof TurnStartPayload)
        || !tx.entries().isAncestor(thread.headEntryId(), job.turnStartEntryId())) {
      throw new IllegalArgumentException("shell job TURN_START must belong to its thread history");
    }
    if (loadUnfinished(job.threadId()).size() >= ShellJobLimits.PER_THREAD) {
      return Admission.THREAD_LIMIT;
    }
    if (tx.state().shellJobs.values().stream()
            .filter(j -> !j.status().terminal() && j.environmentId().equals(job.environmentId()))
            .count()
        >= ShellJobLimits.PER_ENVIRONMENT) {
      return Admission.ENVIRONMENT_LIMIT;
    }
    tx.locks().requireCanLock(LockKey.shellJob(job.id()));
    tx.state().shellJobs.put(job.id(), job);
    tx.locks().lock(LockKey.shellJob(job.id()));
    return Admission.ACCEPTED;
  }

  public Optional<ShellJob> find(UUID id) {
    tx.checkOpen();
    return Optional.ofNullable(tx.state().shellJobs.get(Objects.requireNonNull(id, "id")));
  }

  public Optional<ShellJob> lockForUpdate(UUID id) {
    Optional<ShellJob> found = find(id);
    found.ifPresent(
        job -> {
          tx.locks().requireLocked(LockKey.thread(job.threadId()));
          tx.locks().requireCanLock(LockKey.shellJob(id));
          tx.locks().lock(LockKey.shellJob(id));
        });
    return found;
  }

  public List<ShellJob> loadUnfinished(UUID threadId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.state().shellJobs.values().stream()
        .filter(j -> j.threadId().equals(threadId) && !j.status().terminal())
        .sorted((a, b) -> UuidOrder.COMPARATOR.compare(a.id(), b.id()))
        .toList();
  }

  public List<ShellJob> loadOverdue(Instant cutoff, int limit) {
    tx.checkOpen();
    return tx.state().shellJobs.values().stream()
        .filter(j -> !j.status().terminal() && !j.deadlineAt().isAfter(cutoff))
        .filter(
            j ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.JOB, j.id()))
                    .map(w -> w.leaseUntil() == null || !w.leaseUntil().isAfter(tx.now()))
                    .orElse(true))
        .sorted(
            Comparator.comparing(ShellJob::deadlineAt)
                .thenComparing(ShellJob::id, UuidOrder.COMPARATOR))
        .limit(limit)
        .toList();
  }

  public void update(ShellJob job) {
    tx.checkOpen();
    tx.locks().requireLocked(LockKey.thread(job.threadId()));
    tx.locks().requireLocked(LockKey.shellJob(job.id()));
    job.validateUpdateFrom(find(job.id()).orElseThrow());
    tx.state().shellJobs.put(job.id(), job);
  }

  public void delete(UUID id) {
    ShellJob job = find(id).orElseThrow();
    tx.locks().requireLocked(LockKey.thread(job.threadId()));
    tx.locks().requireLocked(LockKey.shellJob(id));
    tx.state().shellJobs.remove(id);
  }
}
