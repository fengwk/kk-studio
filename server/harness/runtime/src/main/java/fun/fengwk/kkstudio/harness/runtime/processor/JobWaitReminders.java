package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.LiveJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore.JobWait;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.IntSupplier;

/** Reserves and delivers the single non-terminal notification for a closed Builtin turn. */
public final class JobWaitReminders {
  @FunctionalInterface
  public interface Authorization {
    /** Acquire product locks before any Harness locks. */
    void lock(ThreadState thread, TurnIdentity identity) throws AuthorizationDenied;
  }

  public static final class AuthorizationDenied extends RuntimeException {
    public AuthorizationDenied(Throwable cause) {
      super(cause);
    }
  }

  private final HarnessStore store;
  private final DriverRegistry drivers;
  private final IntSupplier intervalMinutes;
  private final String builtinDriver;
  private final Authorization authorization;

  public JobWaitReminders(
      HarnessStore store,
      DriverRegistry drivers,
      IntSupplier intervalMinutes,
      String builtinDriver,
      Authorization authorization) {
    this.store = store;
    this.drivers = drivers;
    this.intervalMinutes = intervalMinutes;
    this.builtinDriver = builtinDriver;
    this.authorization = authorization;
  }

  void reserve(HarnessStore.Transaction tx, ThreadState thread) {
    Turn turn = closedTurn(tx, thread);
    if (turn == null || !isWaiting(tx, thread)) {
      return;
    }
    JobWait existing = tx.work().findJobWait(thread.id()).orElse(null);
    if (turn.matches(existing)) {
      return;
    }
    WorkTarget target = new WorkTarget(WorkTargetType.JOB_WAIT, thread.id());
    tx.work().delete(target);
    Instant started = tx.now();
    // Retain the round marker even after completion (or if disabled), to prevent renewal on replay.
    tx.work()
        .putJobWait(thread.id(), new JobWait(turn.entryId(), turn.identity().controlId(), started));
    int minutes = intervalMinutes.getAsInt();
    if (minutes > 0) {
      tx.work().requestAt(target, started.plus(Duration.ofMinutes(minutes)));
    }
  }

  public void process(ClaimedWork claim) {
    if (!WorkTargetType.JOB_WAIT.equals(claim.target().type())) {
      throw new IllegalArgumentException("not a JOB_WAIT claim");
    }
    try {
      try {
        process(claim, true);
      } catch (AuthorizationDenied denied) {
        // A product @Transactional interceptor may have marked the transaction rollback-only.
        // Consume only the original lease in a clean transaction; never reuse its authorization.
        process(claim, false);
      }
    } catch (ClaimLostSignal lost) {
      // Replacement/deletion/reclamation raced with this delivery; all writes rolled back.
    }
  }

  private void process(ClaimedWork claim, boolean deliver) {
    store.transaction(
        tx -> {
          Long threadId = claim.target().id();
          JobWait expected = tx.work().findJobWait(threadId).orElse(null);
          ThreadState snapshot = tx.threads().find(threadId).orElse(null);
          Turn initial = snapshot == null ? null : closedTurn(tx, snapshot);
          boolean eligible =
              deliver
                  && intervalMinutes.getAsInt() > 0
                  && initial != null
                  && initial.matches(expected);
          if (eligible) {
            authorization.lock(snapshot, initial.identity());
          }
          ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, threadId);
          if (thread == null) {
            throw new ClaimLostSignal();
          }
          Turn current = closedTurn(tx, thread);
          if (eligible
              && initial.equals(current)
              && expected.equals(tx.work().findJobWait(threadId).orElse(null))
              && intervalMinutes.getAsInt() > 0) {
            var activity = ExecutionActivity.read(tx, thread, drivers);
            if (activity.status() == ThreadRuntimeStatus.WAITING) {
              Instant now = tx.now();
              var jobs =
                  LiveJobs.read(tx, thread, activity, drivers).stream()
                      .filter(job -> job.status() == JobStatus.RUNNING)
                      .map(
                          job ->
                              new JobWaitReminder.Item(
                                  job.jobId(),
                                  job.kind(),
                                  minutes(job.startedAt(), now),
                                  job.title()))
                      .toList();
              if (!jobs.isEmpty()) {
                enqueue(
                    tx, thread, new JobWaitReminder(minutes(expected.startedAt(), now), jobs), now);
              }
            }
          }
          WorkClaims.complete(tx, claim);
          return null;
        });
  }

  private static void enqueue(
      HarnessStore.Transaction tx, ThreadState thread, JobWaitReminder reminder, Instant now) {
    UUID id = UUID.randomUUID();
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                id, NotificationKind.JOB_WAIT_REMINDER, thread.id(), null, reminder));
    tx.commands()
        .insert(
            List.of(
                new ThreadCommand(
                    thread.id(),
                    thread.nextCommandSequence(),
                    payload,
                    id,
                    ThreadCommandPayloadJsonCodec.requestHash(payload),
                    null,
                    null,
                    null,
                    now)));
    tx.threads().update(thread.reserveCommandSequences(1, now));
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
  }

  private boolean isWaiting(HarnessStore.Transaction tx, ThreadState thread) {
    return ExecutionActivity.read(tx, thread, drivers).status() == ThreadRuntimeStatus.WAITING;
  }

  private Turn closedTurn(HarnessStore.Transaction tx, ThreadState thread) {
    if (thread.executionControl().isStopped()) {
      return null;
    }
    var entry = tx.entries().loadCurrent(thread.headEntryId()).referencedTurnStartEntry();
    if (entry == null
        || !(entry.payload() instanceof TurnStartPayload start)
        || !thread.id().equals(start.ownerThreadId())
        || start.identity() == null
        || !builtinDriver.equals(start.identity().agent().driverId())) {
      return null;
    }
    return new Turn(entry.id(), start.identity());
  }

  private static long minutes(Instant from, Instant now) {
    return Math.max(0, Duration.between(from, now).toMinutes());
  }

  private record Turn(Long entryId, TurnIdentity identity) {
    boolean matches(JobWait wait) {
      return wait != null
          && entryId.equals(wait.turnStartEntryId())
          && identity.controlId().equals(wait.controlId());
    }
  }
}
