package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.DriverThreadDeletion;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Thread 深删对后台 ShellJob 与 JOB Work 的不变量守卫：绝不依赖数据库 ON DELETE CASCADE。 */
class PostgresqlShellJobDeletionInvariantTest {

  private static final EnvironmentId ENV = EnvironmentId.of(TestIds.id(951));

  private HarnessStore store;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    PostgresqlHarnessStoreFixture.seedEnvironment(ENV.value());
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
  }

  @Test
  void settledShellJobDeletionLeavesNoJobOrWorkRows() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long jobId = registerShellJob(baseline);
    store.transaction(
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(baseline.threadId()).orElseThrow();
          ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
          tx.work().lock(new WorkTarget(WorkTargetType.JOB, jobId)).orElseThrow();
          ShellJobs.finish(tx, job, ShellJobStatus.CANCELLED, null);
          return null;
        });

    assertEquals(0, countShellJobs(baseline.threadId()));
    assertEquals(0, countJobWork(jobId));

    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(baseline.threadId());
              tx.threads().lock(baseline.threadId()).orElseThrow();
              return tx.threads().delete(List.of(baseline.threadId()), new DriverRegistry());
            });

    assertEquals(1, deleted);
    assertFalse(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
    assertEquals(0, countShellJobs(baseline.threadId()));
    assertEquals(0, countJobWork(jobId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from harness_execution_exit where thread_id = ?",
            Integer.class,
            baseline.threadId()));
  }

  @Test
  void terminalShellJobWithoutActiveWorkIsDeletedExplicitlyBeforeThreadRow() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long jobId = registerShellJob(baseline);
    store.transaction(
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(baseline.threadId()).orElseThrow();
          ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
          ShellJob running = job.start(tx.now());
          tx.shellJobs().update(running);
          tx.exits()
              .register(
                  new ExecutionExitFact(
                      new ExecutionIdentity(
                          jobId,
                          baseline.threadId(),
                          baseline.turnStartEntryId(),
                          jobId,
                          1,
                          UUID.randomUUID(),
                          ExecutionExitKind.JOB,
                          null,
                          ENV,
                          "process.exec"),
                      ExecutionExitState.UNCONFIRMED,
                      tx.now(),
                      null,
                      null,
                      null));
          tx.work().lock(new WorkTarget(WorkTargetType.JOB, jobId)).orElseThrow();
          // 终结交付但退出未确认：JOB Work 已删，harness_shell_job 仍保留终态行。
          ShellJobs.finish(
              tx,
              running,
              ShellJobStatus.SUCCEEDED,
              ToolResultJsonCodec.encode(
                  new ToolResult(
                      jobId.toString(),
                      List.of(),
                      false,
                      "{\"process\":{\"outcome\":\"EXITED\",\"exitCode\":0}}")));
          return null;
        });

    assertEquals(1, countShellJobs(baseline.threadId()));
    assertEquals(0, countJobWork(jobId));

    AtomicBoolean verifiedBeforeThreadDelete = new AtomicBoolean();
    DriverThreadDeletion observer =
        new DriverThreadDeletion() {
          @Override
          public List<WorkTarget> lockForDeletion(
              HarnessStore.Transaction tx, List<Long> threadIds) {
            return List.of();
          }

          @Override
          public void deleteLocked(
              HarnessStore.Transaction tx,
              List<Long> threadIds,
              List<WorkTarget> lockedWorkTargets) {
            // Thread 行尚存时，harness_shell_job 必须已被显式删除，而非留待 ON DELETE CASCADE。
            assertTrue(tx.threads().find(baseline.threadId()).isPresent());
            assertTrue(tx.shellJobs().find(jobId).isEmpty());
            verifiedBeforeThreadDelete.set(true);
          }
        };

    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(baseline.threadId());
              tx.threads().lock(baseline.threadId()).orElseThrow();
              return tx.threads().delete(List.of(baseline.threadId()), observer);
            });

    assertEquals(1, deleted);
    assertTrue(verifiedBeforeThreadDelete.get());
    assertEquals(0, countShellJobs(baseline.threadId()));
    assertEquals(0, countJobWork(jobId));
  }

  @Test
  void deleteRejectsUnfinishedReadyShellJobWithoutCascadingOrLeavingOrphanWork() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long jobId = registerShellJob(baseline);

    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(baseline.threadId()).orElseThrow();
                  return tx.threads().delete(List.of(baseline.threadId()), new DriverRegistry());
                }));

    assertTrue(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
    assertEquals(1, countShellJobs(baseline.threadId()));
    assertEquals(1, countJobWork(jobId));
  }

  @Test
  void deleteRejectsUnfinishedRunningShellJobWithoutCascadingOrLeavingOrphanWork() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long jobId = registerShellJob(baseline);
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
          tx.shellJobs().update(job.start(tx.now()));
          return null;
        });

    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(baseline.threadId()).orElseThrow();
                  return tx.threads().delete(List.of(baseline.threadId()), new DriverRegistry());
                }));

    assertTrue(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
    assertEquals(1, countShellJobs(baseline.threadId()));
    assertEquals(1, countJobWork(jobId));
  }

  @Test
  void deleteRejectsTerminalShellJobWithActiveJobWork() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long jobId = registerShellJob(baseline);
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          ShellJob job = tx.shellJobs().lockForUpdate(jobId).orElseThrow();
          ShellJob running = job.start(tx.now());
          tx.shellJobs().update(running);
          // 仅改状态为终态而未删除 JOB Work：深删必须显式拒绝，绝不遗留孤立 JOB Work。
          tx.shellJobs().update(running.finish(ShellJobStatus.SUCCEEDED, "{}", tx.now()));
          return null;
        });

    assertEquals(1, countShellJobs(baseline.threadId()));
    assertEquals(1, countJobWork(jobId));

    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(baseline.threadId()).orElseThrow();
                  return tx.threads().delete(List.of(baseline.threadId()), new DriverRegistry());
                }));

    assertTrue(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
    assertEquals(1, countShellJobs(baseline.threadId()));
    assertEquals(1, countJobWork(jobId));
  }

  private Long registerShellJob(TurnBaseline baseline) {
    return store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          Long jobId = tx.nextId();
          Instant now = tx.now();
          assertEquals(
              ShellJobLimits.Admission.ACCEPTED,
              StoreTestSupport.registerShellJob(
                  tx,
                  new ShellJob(
                      jobId,
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      ENV,
                      "call-1",
                      "Build",
                      "{\"command\":\"echo ok\",\"workdir\":\"/tmp\"}",
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      now,
                      now,
                      null,
                      null,
                      now.plusSeconds(60))));
          return jobId;
        });
  }

  private int countShellJobs(Long threadId) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from harness_shell_job where thread_id = ?", Integer.class, threadId);
    return count == null ? 0 : count;
  }

  private int countJobWork(Long jobId) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'JOB' and target_id = ?",
            Integer.class,
            jobId);
    return count == null ? 0 : count;
  }
}
