package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.*;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.join.*;
import fun.fengwk.kkstudio.harness.api.thread.*;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.SubagentJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.*;

class PostgresqlSubagentJobsTest {
  private HarnessStore store;
  private Baseline root;
  private HarnessRuntime runtime;
  private final AtomicInteger queries = new AtomicInteger();
  private final AtomicReference<String> plan = new AtomicReference<>("");
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private UUID modelId;
  private UUID ownerId;

  @BeforeEach
  void setup() {
    PostgresqlHarnessStoreFixture.reset();
    var counting =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), queries, sql -> !sql.startsWith("explain"));
    store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntrySliceProbe.probingDataSource(
                counting, plan, "with recursive jobs as materialized", 1));
    root = seedThreadBaseline(store);
    modelId = UUID.nameUUIDFromBytes("model-test".getBytes(StandardCharsets.UTF_8));
    ownerId = UUID.randomUUID();
    runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
  }

  @Test
  void snapshotBatchesTwentyJobsWithTheSameQueryCountAndRecursiveHistory() {
    seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    queries.set(0);
    var one = runtime.getThreadSnapshot(root.threadId());
    int oneCount = queries.get();
    for (int i = 1; i < 20; i++) {
      seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    }
    queries.set(0);
    var many = runtime.getThreadSnapshot(root.threadId());
    assertEquals(1, one.jobs().size());
    assertEquals(20, many.jobs().size());
    assertEquals(oneCount, queries.get());
    assertTrue(plan.get().contains("Recursive Union"), plan.get());
    assertEquals(
        many.jobs().stream()
            .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
            .toList(),
        many.jobs());
    var job = many.jobs().getFirst();
    assertEquals(modelId.toString(), job.model());
    assertEquals(ownerId + ":" + modelId, job.modelIdentity());
    assertEquals(1, job.turns());
    assertEquals(0, job.toolCalls());
    assertEquals(JobKind.SUBAGENT, job.kind());
    assertEquals(JobStatus.RUNNING, job.status());
    assertEquals("Inspect", job.title());
    assertEquals("call", job.toolCallId());
    assertEquals(NOW, job.startedAt());
    assertTrue(job.stoppable());
  }

  @Test
  void waitingAndStoppingJobsAreProjectedWithoutCompactionOrRootTickets() {
    var child = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(child.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    var stopping = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, true);
    seed(root.threadId(), JoinDelivery.SETTLE_OWNER_TURN, false);
    seed(null, JoinDelivery.RECEIPT_ONLY, false);
    var jobs =
        store.transaction(
            tx -> SubagentJobs.read(tx, tx.threads().find(root.threadId()).orElseThrow()));
    assertEquals(2, jobs.size());
    assertEquals(
        1,
        jobs.stream()
            .filter(j -> j.jobId().equals(child.invocationId().toString()))
            .findFirst()
            .orElseThrow()
            .waitingJobs());
    var stopped =
        jobs.stream()
            .filter(j -> j.jobId().equals(stopping.invocationId().toString()))
            .findFirst()
            .orElseThrow();
    assertEquals(JobStatus.STOPPING, stopped.status());
    assertFalse(stopped.stoppable());
  }

  private ThreadJoin seed(UUID parent, JoinDelivery delivery, boolean stopped) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(root.threadId());
          if (parent != null) {
            tx.threads().lock(parent);
          }
          UUID child = tx.nextId();
          UUID start = tx.nextId();
          var settings = new BranchSettings(new UUID(0L, 7L), BuiltinExecution.of(modelId, null));
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      root.sessionId(),
                      root.rootEntryId(),
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT,
                          settings,
                          child,
                          null,
                          new TurnIdentity(
                              start,
                              child,
                              new UUID(0L, 999L),
                              new TurnIdentity.AgentRef(settings.agentId(), ownerId, "builtin"),
                              new TurnIdentity.Placement(child, new UUID(0L, 998L), "/"),
                              List.of(),
                              root.rootEntryId(),
                              0)),
                      NOW));
          UUID input = tx.nextId();
          tx.entries().insert(new Entry(input, root.sessionId(), start, userMessagePayload(), NOW));
          UUID answer = tx.nextId();
          tx.entries().insert(assistantEntry(answer, root.sessionId(), input, NOW));
          UUID end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      root.sessionId(),
                      answer,
                      new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null, null),
                      NOW));
          tx.threads()
              .insert(
                  new ThreadState(
                      child,
                      root.sessionId(),
                      parent,
                      end,
                      "a".repeat(64),
                      "job-" + child,
                      parent == null ? child : root.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      stopped ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE,
                      0,
                      2,
                      0,
                      NOW,
                      NOW));
          var source = command(child, 1, tx.nextId());
          tx.commands().insert(List.of(source));
          tx.commands().loadQueued(child);
          tx.commands().update(List.of(source.markApplied(start)));
          var join =
              new ThreadJoin(
                  tx.nextId(),
                  "a".repeat(64),
                  parent,
                  child,
                  1,
                  null,
                  0,
                  null,
                  null,
                  null,
                  NOW,
                  NOW,
                  delivery,
                  "Inspect",
                  "call");
          tx.joins().insert(join);
          return join;
        });
  }
}
