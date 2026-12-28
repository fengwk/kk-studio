package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

public abstract class HarnessStoreShellJobContract {
  protected abstract HarnessStore createStore();

  private static final EnvironmentId ENV = EnvironmentId.of(new UUID(0, 901));

  private ShellJob job(HarnessStore.Transaction tx, TurnBaseline b) {
    return new ShellJob(
        tx.nextId(),
        b.threadId(),
        b.turnStartEntryId(),
        ENV,
        "call",
        "Build",
        "{}",
        ShellJobStatus.READY,
        null,
        null,
        null,
        T1,
        T1,
        null,
        null,
        T3);
  }

  private ShellJobLimits.Admission insert(HarnessStore store, TurnBaseline b) {
    return store.transaction(
        tx -> {
          tx.threads().lock(b.threadId()).orElseThrow();
          return tx.shellJobs().insert(job(tx, b));
        });
  }

  @Test
  void enforcesThreadLimitAndReleasesTerminalQuota() {
    HarnessStore store = createStore();
    TurnBaseline b = seedTurnBaseline(store);
    for (int i = 0; i < ShellJobLimits.PER_THREAD; i++) {
      assertEquals(ShellJobLimits.Admission.ACCEPTED, insert(store, b));
    }
    assertEquals(ShellJobLimits.Admission.THREAD_LIMIT, insert(store, b));
    store.transaction(
        tx -> {
          tx.threads().lock(b.threadId()).orElseThrow();
          ShellJob old = tx.shellJobs().loadUnfinished(b.threadId()).getFirst();
          tx.shellJobs().lockForUpdate(old.id()).orElseThrow();
          ShellJob cancelled =
              old.requestCancellation(JobCancelReason.USER, T2)
                  .finish(ShellJobStatus.CANCELLED, null, T2);
          tx.shellJobs().update(cancelled);
          assertEquals(15, tx.shellJobs().loadUnfinished(b.threadId()).size());
          return null;
        });
    assertEquals(ShellJobLimits.Admission.ACCEPTED, insert(store, b));
  }

  @Test
  void enforcesEnvironmentLimitAcrossThreads() {
    HarnessStore store = createStore();
    for (int t = 0; t < 2; t++) {
      TurnBaseline b = seedTurnBaseline(store);
      for (int i = 0; i < 16; i++) {
        assertEquals(ShellJobLimits.Admission.ACCEPTED, insert(store, b));
      }
    }
    assertEquals(
        ShellJobLimits.Admission.ENVIRONMENT_LIMIT, insert(store, seedTurnBaseline(store)));
  }

  @Test
  void comparesFrozenRequestByJsonValueRatherThanJsonbFormatting() {
    HarnessStore store = createStore();
    TurnBaseline b = seedTurnBaseline(store);
    store.transaction(
        tx -> {
          tx.threads().lock(b.threadId()).orElseThrow();
          ShellJob job =
              new ShellJob(
                  tx.nextId(),
                  b.threadId(),
                  b.turnStartEntryId(),
                  ENV,
                  "call",
                  "Build",
                  "{\"command\":\"printf x\",\"workdir\":\"/tmp\",\"timeout_seconds\":1800}",
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  T1,
                  T1,
                  null,
                  null,
                  T3);
          assertEquals(ShellJobLimits.Admission.ACCEPTED, tx.shellJobs().insert(job));
          tx.shellJobs().update(job.start(T2));
          assertEquals(
              ShellJobStatus.RUNNING, tx.shellJobs().find(job.id()).orElseThrow().status());
          return null;
        });
  }

  @Test
  void locksUpdatesAndRollsBackWithoutPublishingRecords() {
    HarnessStore store = createStore();
    TurnBaseline b = seedTurnBaseline(store);
    UUID id =
        store.transaction(
            tx -> {
              tx.threads().lock(b.threadId()).orElseThrow();
              ShellJob job = job(tx, b);
              assertEquals(ShellJobLimits.Admission.ACCEPTED, tx.shellJobs().insert(job));
              return job.id();
            });
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.shellJobs().update(tx.shellJobs().find(id).orElseThrow().start(T2));
                  return null;
                }));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(b.threadId()).orElseThrow();
                  ShellJob old = tx.shellJobs().lockForUpdate(id).orElseThrow();
                  tx.shellJobs().update(old.start(T2));
                  throw new IllegalArgumentException("rollback");
                }));
    store.transaction(
        tx -> {
          tx.threads().lock(b.threadId()).orElseThrow();
          ShellJob old = tx.shellJobs().lockForUpdate(id).orElseThrow();
          assertEquals(ShellJobStatus.READY, old.status());
          ShellJob running = old.start(T2);
          tx.shellJobs().update(running);
          ShellJob finished = running.finish(ShellJobStatus.FAILED, "{}", T3);
          tx.shellJobs().update(finished);
          assertEquals(ShellJobStatus.FAILED, tx.shellJobs().find(id).orElseThrow().status());
          assertThrows(IllegalArgumentException.class, () -> tx.shellJobs().update(running));
          tx.shellJobs().delete(id);
          assertTrue(tx.shellJobs().find(id).isEmpty());
          return null;
        });
  }
}
