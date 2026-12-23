package fun.fengwk.kkstudio.harness.runtime.processor;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;

/** 环境无关的超期收敛，每个候选使用独立事务，允许多节点同时运行。 */
@Slf4j
public final class ShellJobSweep {
  private static final Duration MARGIN = ShellJobProcessor.EXIT_GRACE.plusMinutes(1);
  private final HarnessStore store;
  private final ShellJobs jobs;

  public ShellJobSweep(HarnessStore store, ShellJobs jobs) {
    this.store = store;
    this.jobs = jobs;
  }

  public void sweep() {
    try {
      var candidates =
          store.transaction(tx -> tx.shellJobs().loadOverdue(tx.now().minus(MARGIN), 32));
      for (var candidate : candidates) {
        if (Thread.currentThread().isInterrupted()) {
          return;
        }
        try {
          store.transaction(
              tx -> {
                ThreadTreeLocks.lockForThread(tx, candidate.threadId());
                if (tx.threads().lock(candidate.threadId()).isEmpty()) {
                  return null;
                }
                var job = tx.shellJobs().lockForUpdate(candidate.id()).orElse(null);
                if (job == null
                    || job.status().terminal()
                    || job.deadlineAt().isAfter(tx.now().minus(MARGIN))) {
                  return null;
                }
                var target = new WorkTarget(WorkTargetType.JOB, job.id());
                var work = tx.work().lock(target).orElse(null);
                if (work != null
                    && work.leaseUntil() != null
                    && work.leaseUntil().isAfter(tx.now())) {
                  return null;
                }
                jobs.finish(
                    tx,
                    job,
                    job.status() == ShellJobStatus.READY
                        ? ShellJobStatus.TIMED_OUT
                        : ShellJobStatus.UNKNOWN,
                    null);
                return null;
              });
        } catch (RuntimeException failure) {
          log.warn("Failed to expire shell job {}", candidate.id(), failure);
        }
      }
    } catch (RuntimeException failure) {
      log.warn("Failed to load overdue shell jobs", failure);
    }
  }
}
