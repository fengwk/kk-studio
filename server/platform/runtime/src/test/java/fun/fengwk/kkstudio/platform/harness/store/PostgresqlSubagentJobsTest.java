package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.*;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.*;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.join.*;
import fun.fengwk.kkstudio.harness.api.thread.*;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.SubagentJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;

import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.*;

class PostgresqlSubagentJobsTest {
  private static final Long CHILD_AGENT = TestIds.id(7);
  private static final String MODEL_CONFIG =
      """
      {"limit":{"context":128000,"output":8192},
       "abilities":{"tools":true,"reasoning":true,"inputModalities":["TEXT"]},
       "defaultVariant":"default",
       "variants":[{"id":"default","promptCacheRetention":"NONE"}],
       "pricing":{"base":{"input":"0","output":"0","cacheRead":"0","cacheWrite":"0",
         "cacheWriteByTtl":{},"reasoning":null},"rules":[],"changes":[]}}
      """;
  private HarnessStore store;
  private final Long owner = nextFixtureId();
  private Baseline root;
  private HarnessRuntime runtime;
  private DriverRegistry drivers;
  private final AtomicInteger queries = new AtomicInteger();
  private final AtomicReference<String> plan = new AtomicReference<>("");
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  @BeforeEach
  void setup() {
    PostgresqlHarnessStoreFixture.reset();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, 'owner', 'x', 'USER')",
            owner);
    var counting =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), queries, sql -> !sql.startsWith("explain"));
    store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntrySliceProbe.probingDataSource(
                counting, plan, "from harness_thread_join j", 1));
    root = seedThreadBaseline(store);
    drivers = new DriverRegistry(new FakeAgentDriver("builtin"));
    runtime = new HarnessRuntime(store, drivers, () -> null);
  }

  @Test
  void snapshotBatchesTwentyJobsWithTheSameQueryCount() {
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
    assertFalse(plan.get().isBlank(), plan.get());
    assertFalse(plan.get().contains("Recursive Union"), plan.get());
    assertEquals(
        many.jobs().stream()
            .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
            .toList(),
        many.jobs());
    var job = many.jobs().getFirst();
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
  void waitingAndStoppingJobsAreProjectedWithoutCompaction() {
    var child = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(child.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    var stopping = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, true);
    seed(root.threadId(), JoinDelivery.SETTLE_OWNER_TURN, false);
    var jobs =
        store.transaction(
            tx -> SubagentJobs.read(tx, tx.threads().find(root.threadId()).orElseThrow(), drivers));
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

  /** 子任务创建时不带模型覆盖，因此显示子 Agent 当前的默认模型，更换默认模型后随之变化。 */
  @Test
  void runningJobShowsTheCurrentModelOfItsAgent() {
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    Long provider = nextFixtureId();
    jdbc.update(
        "insert into provider (id, owner_user_id, name, kind) values (?, ?, 'provider', 'openai')",
        provider,
        owner);
    Long first = insertModel(jdbc, owner, provider, "first-model");
    Long second = insertModel(jdbc, owner, provider, "second-model");
    jdbc.update(
        "insert into agent (id, owner_user_id, name, driver, default_model_id) values (?, ?, 'reviewer', 'builtin', ?)",
        CHILD_AGENT,
        owner,
        first);
    Long child = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false).childThreadId();

    assertEquals("first-model", shownModel(child));
    jdbc.update("update agent set default_model_id = ? where id = ?", second, CHILD_AGENT);
    assertEquals("second-model", shownModel(child));
  }

  private static Long insertModel(JdbcTemplate jdbc, Long owner, Long provider, String name) {
    Long id = nextFixtureId();
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values (?, ?, ?, 'MODEL', ?, 'wire', ?::jsonb)",
        id,
        owner,
        name,
        provider,
        MODEL_CONFIG);
    return id;
  }

  @Test
  void twentyWaitingDirectChildrenKeepOneBatchQueryCount() {
    ThreadJoin first = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(first.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    queries.set(0);
    var one = runtime.getThreadSnapshot(root.threadId());
    int oneCount = queries.get();
    assertEquals(1, one.jobs().size());
    assertEquals(1, one.jobs().getFirst().waitingJobs());

    for (int i = 1; i < 20; i++) {
      ThreadJoin child = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
      seed(child.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    }
    queries.set(0);
    var many = runtime.getThreadSnapshot(root.threadId());
    assertEquals(20, many.jobs().size());
    assertEquals(oneCount, queries.get(), "20 个各自等待的直接子任务必须与 1 个等待子任务保持相同查询数");
    for (var job : many.jobs()) {
      assertEquals(1, job.waitingJobs());
    }
  }

  @Test
  void recursiveGrandchildWaitingKeepsOneBatchQuery() {
    ThreadJoin child = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    ThreadJoin grandchild = seed(child.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    queries.set(0);
    var one = runtime.getThreadSnapshot(root.threadId());
    int oneCount = queries.get();
    assertEquals(1, one.jobs().size());
    assertEquals(1, one.jobs().getFirst().waitingJobs());

    for (int i = 1; i < 20; i++) {
      seed(child.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    }
    seed(grandchild.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    queries.set(0);
    var many = runtime.getThreadSnapshot(root.threadId());
    assertEquals(oneCount, queries.get());
    assertEquals(1, many.jobs().size());
    assertEquals(20, many.jobs().getFirst().waitingJobs(), "只计子 Thread 的直接后台任务，孙任务由子任务自身聚合");
  }

  private String shownModel(Long child) {
    var jdbc = JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource());
    var snapshot = runtime.getThreadSnapshot(root.threadId());
    var lookup =
        new HarnessResponseCatalog(
                new AgentAccessQuery(jdbc),
                new ModelRepository(jdbc),
                new HarnessThreadTreeActorQuery(jdbc),
                new ModelRuntimeConfigParser(JsonMapper.builder().build()),
                new DriverRegistry())
            .lookup(List.of(), List.of(), List.of(child));
    var job =
        HarnessRuntimeResponseMapper.toSnapshotDto(snapshot, Map.of(), lookup).getJobs().getFirst();
    assertEquals(child.toString(), job.getChildThreadId());
    assertEquals("reviewer", job.getAgent());
    return job.getModel();
  }

  @Test
  void waitingJobsUseChildActivityOnlyWhenBackgroundWorkExists() {
    var waiting = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(waiting.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(waiting.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);

    var busyInput = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, false);
    seed(busyInput.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);
    queueCommand(busyInput.childThreadId(), 2L);

    var stopping = seed(root.threadId(), JoinDelivery.NOTIFY_PARENT, true);
    seed(stopping.childThreadId(), JoinDelivery.NOTIFY_PARENT, false);

    var jobs = runtime.getThreadSnapshot(root.threadId()).jobs();
    assertEquals(3, jobs.size());
    assertEquals(2, jobFor(jobs, waiting).waitingJobs());
    assertNull(jobFor(jobs, busyInput).waitingJobs(), "仍有待消费输入时子活动为 RUNNING，不报告后台等待");
    assertEquals(JobStatus.STOPPING, jobFor(jobs, stopping).status());
    assertNull(jobFor(jobs, stopping).waitingJobs(), "STOPPED 下有后台任务时子活动为 EXIT_PENDING，不报告后台等待");
  }

  private static JobView jobFor(List<JobView> jobs, ThreadJoin join) {
    return jobs.stream()
        .filter(job -> job.jobId().equals(join.invocationId().toString()))
        .findFirst()
        .orElseThrow();
  }

  private void queueCommand(Long threadId, long sequence) {
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          tx.threads()
              .update(
                  thread.reserveCommandSequences(
                      Math.toIntExact(sequence + 1 - thread.nextCommandSequence()),
                      NOW.plusSeconds(1)));
          tx.commands().insert(List.of(command(threadId, sequence, UUID.randomUUID())));
          return null;
        });
  }

  private ThreadJoin seed(Long parent, JoinDelivery delivery, boolean stopped) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(root.threadId());
          tx.threads().lock(parent);
          Long child = tx.nextId();
          Long start = tx.nextId();
          var settings = new BranchSettings(CHILD_AGENT, null);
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
                          new TurnIdentity(
                              start,
                              owner,
                              TestIds.id(999),
                              new TurnIdentity.AgentRef(settings.agentId(), owner, "builtin"),
                              new TurnIdentity.Placement(child, owner, "/"),
                              List.of(),
                              0)),
                      NOW));
          Long input = tx.nextId();
          tx.entries().insert(new Entry(input, root.sessionId(), start, userMessagePayload(), NOW));
          Long answer = tx.nextId();
          tx.entries().insert(assistantEntry(answer, root.sessionId(), input, NOW));
          Long end = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      root.sessionId(),
                      answer,
                      new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                      NOW));
          tx.threads()
              .insert(
                  new ThreadState(
                      child,
                      root.sessionId(),
                      parent,
                      end,
                      null,
                      "job-" + child,
                      root.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      stopped ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE,
                      0,
                      2,
                      0,
                      NOW,
                      NOW));
          var source = command(child, 1, TestIds.key(tx.nextId()));
          tx.commands().insert(List.of(source));
          tx.commands().loadQueued(child);
          tx.commands().update(List.of(source.markApplied(start)));
          var join =
              new ThreadJoin(
                  tx.nextId(),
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
