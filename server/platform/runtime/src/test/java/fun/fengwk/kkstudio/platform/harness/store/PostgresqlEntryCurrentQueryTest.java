package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPathTestMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import javax.sql.DataSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PostgreSQL 当前状态、祖先与计数的真实查询边界。
 *
 * <p>计划文本来自生产语句自身。冷读取不得先执行完整 entry_path，窄结果也不得进入完整路径缓存。
 */
class PostgresqlEntryCurrentQueryTest {

  private final AtomicInteger fullPathCounter = new AtomicInteger();
  private final AtomicReference<String> plan = new AtomicReference<>("");
  private HarnessStore store;

  @BeforeEach
  void setUp() {
    PostgresqlHarnessStoreFixture.reset();
    fullPathCounter.set(0);
    plan.set("");
    DataSource counting =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), fullPathCounter);
    store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntrySliceProbe.probingDataSource(
                counting, plan, "with recursive current_anchor", 1));
  }

  @AfterEach
  void tearDown() {
    PostgresqlHarnessStoreFixture.reset();
  }

  /** 测试意图：尾部控制 Entry 后，冷递归停在 settings、closed turn 与其引用，不读取更老 ROOT。 */
  @Test
  void coldCurrentStopsAtClosedAnchorsAndDoesNotCachePartialPath() {
    Baseline baseline = seedThreadBaseline(store);
    BranchSettings live = settings("live");
    BranchSettings applied = settings("applied");
    Long start =
        insert(baseline, baseline.rootEntryId(), turn(baseline, TurnStartReason.INPUT, live), 1);
    Long user = insert(baseline, start, userPayload(), 2);
    Long end = insert(baseline, user, closed(start), 3);
    Long settingsEntry =
        insert(baseline, end, new SettingsPayload(applied, baseline.threadId()), 4);
    Long head =
        insert(
            baseline,
            settingsEntry,
            new NotificationPayload(
                UUID.randomUUID(),
                NotificationKind.JOB_RESULT,
                baseline.threadId(),
                new JobReceipt(
                    "901",
                    JobKind.SUBAGENT,
                    JobStatus.COMPLETED,
                    "agent",
                    null,
                    null,
                    null,
                    null,
                    null,
                    JobSource.KK),
                null),
            5);
    fullPathCounter.set(0);

    EntryCurrentState state = store.transaction(tx -> tx.entries().loadCurrent(head));

    assertEquals(head, state.head().id());
    assertEquals(end, state.headIgnoringTrailingControlEntries().id());
    assertTrue(state.openTurnStart().isEmpty());
    assertEquals(start, state.referencedTurnStartEntry().id());
    assertEquals(applied, state.baseSettings());
    assertEquals(0, fullPathCounter.get(), "冷 current 不得先读取完整路径");
    assertRecursiveRows(6, "控制尾部读到被引用 TURN_START 后停止，不读 ROOT");
    Long missing = nextFixtureId();
    assertThrows(
        IllegalArgumentException.class,
        () -> store.transaction(tx -> tx.entries().loadCurrent(missing)));
    store.transaction(
        tx -> {
          tx.entries().loadPath(head);
          EntryCurrentState warm = tx.entries().loadCurrent(head);
          assertEquals(applied, warm.baseSettings());
          assertEquals(1, fullPathCounter.get(), "已缓存完整路径直接派生，无需重复查询");
          return null;
        });
    fullPathCounter.set(0);
    store.transaction(
        tx -> {
          assertEquals(baseline.rootEntryId(), tx.entries().loadPath(head).root().id());
          assertEquals(1, fullPathCounter.get(), "冷 current 的锚点不得进入完整路径缓存");
          return null;
        });
  }

  /** 测试意图：尾部 NATIVE_COMPACTION 后，冷 loadCurrent 与完整 EntryPath 派生得到的 EntryCurrentState 完全一致。 */
  @Test
  void trailingNativeCompactionYieldsConsistentEntryCurrentState() {
    Baseline baseline = seedThreadBaseline(store);
    BranchSettings live = settings("live");
    Long start =
        insert(baseline, baseline.rootEntryId(), turn(baseline, TurnStartReason.INPUT, live), 1);
    Long user = insert(baseline, start, userPayload(), 2);
    Long end = insert(baseline, user, closed(start), 3);
    NativeCompactionPayload payload = new NativeCompactionPayload("auto", null, 0L, 12L, null);
    Long compactionAudit = insert(baseline, end, payload, 4);

    EntryCurrentState coldState =
        store.transaction(tx -> tx.entries().loadCurrent(compactionAudit));

    EntryPath fullPath = store.transaction(tx -> tx.entries().loadPath(compactionAudit));
    EntryCurrentState fromPath = EntryCurrentState.from(fullPath);

    assertEquals(fromPath.head().id(), coldState.head().id());
    assertEquals(
        fromPath.headIgnoringTrailingControlEntries().id(),
        coldState.headIgnoringTrailingControlEntries().id());
    assertEquals(end, coldState.headIgnoringTrailingControlEntries().id());
    assertEquals(fromPath.openTurnStart().map(Entry::id), coldState.openTurnStart().map(Entry::id));
    assertTrue(coldState.openTurnStart().isEmpty());
    assertEquals(
        fromPath.referencedTurnStartEntry().id(), coldState.referencedTurnStartEntry().id());
    assertEquals(start, coldState.referencedTurnStartEntry().id());
    assertEquals(fromPath.baseSettings(), coldState.baseSettings());
    assertEquals(live, coldState.baseSettings());
  }

  /** 测试意图：open compaction 的 settings 不替换真实模型，且递归在该 TURN_START 停止。 */
  @Test
  void compactionTurnDoesNotPolluteSettingsAndStopsAtOpenTurn() {
    Baseline baseline = seedThreadBaseline(store);
    BranchSettings live = settings("live");
    Long start =
        insert(baseline, baseline.rootEntryId(), turn(baseline, TurnStartReason.INPUT, live), 1);
    Long user = insert(baseline, start, userPayload(), 2);
    Long end = insert(baseline, user, closed(start), 3);
    Long compaction =
        insert(
            baseline,
            end,
            new CompactionStartPayload(
                CompactionStart.pending(CompactionTrigger.THRESHOLD, baseline.rootEntryId()),
                settings("poison"),
                baseline.threadId(),
                null),
            4);
    fullPathCounter.set(0);

    EntryCurrentState open = store.transaction(tx -> tx.entries().loadCurrent(compaction));

    assertTrue(open.openTurnStart().isEmpty());
    assertEquals(compaction, open.openCompactionStart().orElseThrow().id());
    assertNull(open.referencedTurnStartEntry());
    assertEquals(live, open.baseSettings());
    assertEquals(0, fullPathCounter.get());
    assertRecursiveRows(5, "open compaction 回溯到最近真实 settings 后停止，不读 ROOT");
    assertEquals(
        EntryCurrentState.from(store.transaction(tx -> tx.entries().loadPath(compaction))), open);
  }

  /** 测试意图：已缓存完整路径直接派生；另一分支与未知目标不是祖先，head 缺失被拒绝。 */
  @Test
  void ancestorIncludesHeadAndRejectsOtherBranchWithoutReadingPayload() {
    DataSource counting =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), fullPathCounter);
    store =
        PostgresqlHarnessStoreFixture.create(
            PostgresqlEntrySliceProbe.probingDataSource(
                counting, plan, "with recursive ancestor_path", 3));
    Baseline left = seedThreadBaseline(store);
    Long start =
        insert(left, left.rootEntryId(), turn(left, TurnStartReason.INPUT, settings("live")), 1);
    Long head = insert(left, start, userPayload(), 2);
    Long otherRoot =
        store.transaction(
            tx -> {
              Long sessionId = tx.nextId();
              Long rootId = tx.nextId();
              tx.sessions().insert(session(sessionId));
              tx.entries().insert(rootEntry(rootId, sessionId));
              return rootId;
            });
    Long unknown = nextFixtureId();
    fullPathCounter.set(0);

    store.transaction(
        tx -> {
          tx.entries().loadPath(head);
          assertTrue(tx.entries().isAncestor(head, head));
          assertTrue(tx.entries().isAncestor(head, left.rootEntryId()));
          assertFalse(tx.entries().isAncestor(head, otherRoot));
          assertFalse(tx.entries().isAncestor(head, unknown));
          assertEquals(1, fullPathCounter.get(), "已缓存路径不得再执行祖先查询");
          assertTrue(plan.get().isBlank(), "缓存命中不得解释祖先 SQL");
          assertThrows(
              IllegalArgumentException.class, () -> tx.entries().isAncestor(unknown, head));
          return null;
        });

    fullPathCounter.set(0);
    assertTrue(
        Boolean.TRUE.equals(
            store.transaction(tx -> Boolean.valueOf(tx.entries().isAncestor(head, head)))));
    assertEquals(0, fullPathCounter.get(), "冷祖先查询自身直接命中，不读取完整路径");
    assertRecursiveRows(1, "命中自身立即停止");

    fullPathCounter.set(0);
    assertTrue(
        Boolean.TRUE.equals(
            store.transaction(tx -> Boolean.valueOf(tx.entries().isAncestor(head, start)))));
    assertEquals(0, fullPathCounter.get(), "冷祖先查询直接父命中，不读取完整路径");
    assertRecursiveRows(2, "命中直接父立即停止");

    fullPathCounter.set(0);
    boolean coldOtherBranch =
        store.transaction(tx -> Boolean.valueOf(tx.entries().isAncestor(head, otherRoot)));
    assertFalse(coldOtherBranch);
    assertEquals(0, fullPathCounter.get(), "冷祖先查询不得先读取完整路径");
    assertRecursiveRows(3, "其它分支必须走到当前 ROOT 才能返回 false");
    fullPathCounter.set(0);
    store.transaction(
        tx -> {
          tx.entries().loadPath(head);
          assertEquals(1, fullPathCounter.get(), "冷祖先结果不得进入完整路径缓存");
          return null;
        });
  }

  /** 测试意图：计数只读取路径计数列的主键点查；同事务显式 loadPath 仍须执行完整路径 CTE。 */
  @Test
  void metricsUsePrimaryKeyLookupAndDoNotPopulatePathCache() {
    DataSource counting =
        PostgresqlEntryPathCteCounter.countingDataSource(
            PostgresqlHarnessStoreFixture.dataSource(), fullPathCounter);
    DataSource probing =
        PostgresqlEntrySliceProbe.probingDataSource(
            counting,
            plan,
            "select path_turn_count, path_tool_call_count from harness_entry where id = ?",
            1);
    store = PostgresqlHarnessStoreFixture.create(probing);
    Baseline baseline = seedThreadBaseline(store);
    Long input =
        insert(
            baseline,
            baseline.rootEntryId(),
            turn(baseline, TurnStartReason.INPUT, settings("live")),
            1);
    Long user = insert(baseline, input, userPayload(), 2);
    Long assistant = insert(baseline, user, assistantPayload(1), 3);
    Long toolResult = insert(baseline, assistant, toolResultPayload(assistant), 4);
    Long inputEnd = insert(baseline, toolResult, closed(input), 5);
    Long continuation =
        insert(
            baseline, inputEnd, turn(baseline, TurnStartReason.CONTINUATION, settings("live")), 6);
    Long continuationAssistant = insert(baseline, continuation, assistantPayload(0), 7);
    Long continuationEnd = insert(baseline, continuationAssistant, closed(continuation), 8);
    Long compaction =
        insert(
            baseline,
            continuationEnd,
            new CompactionStartPayload(
                CompactionStart.pending(CompactionTrigger.THRESHOLD, baseline.rootEntryId()),
                settings("poison"),
                baseline.threadId(),
                null),
            9);
    Long summary = insert(baseline, compaction, new CompactionPayload("summary", null), 10);
    Long compactionEnd =
        insert(
            baseline,
            summary,
            new CompactionEndPayload(compaction, TurnEndOutcome.COMPLETED, true, null),
            11);
    Long stop =
        insert(
            baseline,
            compactionEnd,
            new StopPayload(TurnEndReason.USER_STOP, baseline.threadId()),
            12);
    fullPathCounter.set(0);

    store.transaction(
        tx -> {
          // Use an index plan on the small fixture; the assertion checks the lookup shape.
          new JdbcTemplate(probing).execute("set local enable_seqscan = off");
          EntryPathMetrics metrics = tx.entries().loadPathMetrics(stop);
          assertEquals(new EntryPathMetrics(2, 1), metrics);
          assertEquals(0, fullPathCounter.get(), "metrics 点查不得先读取完整路径");
          assertMetricsPointLookupPlan();

          EntryPath path = tx.entries().loadPath(stop);
          assertEquals(1, fullPathCounter.get(), "同事务 loadPath 证明 metrics 未填充完整路径缓存");
          assertEquals(metrics, EntryPathTestMetrics.from(path.entries()));
          assertEquals(metrics, tx.entries().loadPathMetrics(stop));
          assertEquals(1, fullPathCounter.get(), "缓存命中的 metrics 仍是点查，不递归读取路径");
          return null;
        });

    Long missing = nextFixtureId();
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> store.transaction(tx -> tx.entries().loadPathMetrics(missing)));
    assertEquals("entry " + missing + " does not exist", error.getMessage());
  }

  /** 测试意图：从共享闭合前缀生成多分支；不同回合原因与 assistant 0/1/n tool_call 均匹配独立期望和完整路径参考。 */
  @Test
  void generatedBranchMetricsMatchFullEntryPathReference() {
    Baseline baseline = seedThreadBaseline(store);
    assertMetricsMatchFullPath(baseline.rootEntryId(), new EntryPathMetrics(0, 0));
    Long prefixStart =
        insert(
            baseline,
            baseline.rootEntryId(),
            turn(baseline, TurnStartReason.INPUT, settings("prefix")),
            1);
    Long prefixUser = insert(baseline, prefixStart, userPayload(), 2);
    Long prefixAssistant = insert(baseline, prefixUser, assistantPayload(0), 3);
    Long closedPrefix = insert(baseline, prefixAssistant, closed(prefixStart), 4);
    assertMetricsMatchFullPath(closedPrefix, new EntryPathMetrics(1, 0));

    Long inputStart =
        insert(baseline, closedPrefix, turn(baseline, TurnStartReason.INPUT, settings("input")), 5);
    Long inputUser = insert(baseline, inputStart, userPayload(), 6);
    Long inputAssistant = insert(baseline, inputUser, assistantPayload(0), 7);
    Long inputEnd = insert(baseline, inputAssistant, closed(inputStart), 8);
    assertMetricsMatchFullPath(inputEnd, new EntryPathMetrics(2, 0));

    Long continuationStart =
        insert(
            baseline,
            closedPrefix,
            turn(baseline, TurnStartReason.CONTINUATION, settings("continuation")),
            9);
    Long continuationAssistant = insert(baseline, continuationStart, assistantPayload(0), 10);
    Long continuationEnd = insert(baseline, continuationAssistant, closed(continuationStart), 11);
    assertMetricsMatchFullPath(continuationEnd, new EntryPathMetrics(2, 0));

    Long stop =
        insert(
            baseline,
            closedPrefix,
            new StopPayload(TurnEndReason.USER_STOP, baseline.threadId()),
            12);
    assertMetricsMatchFullPath(stop, new EntryPathMetrics(1, 0));

    Long compaction =
        insert(
            baseline,
            closedPrefix,
            new CompactionStartPayload(
                CompactionStart.pending(CompactionTrigger.THRESHOLD, baseline.rootEntryId()),
                settings("compaction"),
                baseline.threadId(),
                null),
            13);
    assertMetricsMatchFullPath(compaction, new EntryPathMetrics(1, 0));

    int[] toolCallCounts = {0, 1, 5};
    for (int index = 0; index < toolCallCounts.length; index++) {
      Long start =
          insert(
              baseline,
              closedPrefix,
              turn(baseline, TurnStartReason.INPUT, settings("tools-" + index)),
              14 + index * 3);
      Long user = insert(baseline, start, userPayload(), 15 + index * 3);
      Long assistant =
          insert(baseline, user, assistantPayload(toolCallCounts[index]), 16 + index * 3);
      // Incomplete tool results are intentionally left at the path head; no child is appended.
      assertMetricsMatchFullPath(assistant, new EntryPathMetrics(2, toolCallCounts[index]));
    }
  }

  private void assertMetricsPointLookupPlan() {
    String explain = plan.get();
    assertTrue(
        explain.contains("harness_entry_pkey"),
        () -> "metrics plan must use the harness_entry primary-key index:\\n" + explain);
    assertFalse(
        explain.contains("Recursive Union"), () -> "metrics must not recurse:\\n" + explain);
  }

  private void assertMetricsMatchFullPath(Long headEntryId, EntryPathMetrics expected) {
    EntryPathMetrics fromSql = store.transaction(tx -> tx.entries().loadPathMetrics(headEntryId));
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(headEntryId));
    assertEquals(expected, fromSql, "SQL metrics match independent expected counts");
    assertEquals(
        expected, EntryPathTestMetrics.from(path.entries()), "full path reference metrics");
  }

  private void assertRecursiveRows(int rows, String reason) {
    assertTrue(
        plan.get()
            .lines()
            .anyMatch(
                line ->
                    line.contains("Recursive Union")
                        && line.matches(".*\\(actual [^)]*rows=" + rows + " loops=1\\).*")),
        () -> reason + "：\n" + plan.get());
  }

  private Long insert(Baseline baseline, Long parentId, EntryPayload payload, int seconds) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      id,
                      baseline.sessionId(),
                      parentId,
                      payload,
                      Instant.ofEpochMilli(1000L + seconds * 1000L)));
          return id;
        });
  }

  private static TurnStartPayload turn(
      Baseline baseline, TurnStartReason reason, BranchSettings settings) {
    return new TurnStartPayload(reason, settings, baseline.threadId());
  }

  private static TurnEndPayload closed(Long turnStartId) {
    return new TurnEndPayload(
        turnStartId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT);
  }

  private static MessagePayload userPayload() {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
        null,
        null);
  }

  private static MessagePayload toolResultPayload(Long assistantEntryId) {
    String callId = "call-0";
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.TOOL,
            List.of(
                new ToolResultMessageContent(
                    callId, "bash", "bash", List.of(new TextMessageContent("ok")), false, "{}"))),
        null,
        new ToolResultMetadata(
            nextFixtureId(), assistantEntryId, 0, ToolResultStatus.SUCCEEDED, null, null));
  }

  private static MessagePayload assistantPayload(int toolCallCount) {
    List<AgentMessageContent> contents = new ArrayList<>();
    contents.add(new TextMessageContent("answer"));
    for (int index = 0; index < toolCallCount; index++) {
      contents.add(new ToolCallMessageContent("call-" + index, "bash", "bash", "{}"));
    }
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, contents),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
        null);
  }

  private static BranchSettings settings(String agent) {
    return new BranchSettings(
        UUID.nameUUIDFromBytes(agent.getBytes(StandardCharsets.UTF_8)),
        BuiltinExecution.of(
            UUID.nameUUIDFromBytes("claude".getBytes(StandardCharsets.UTF_8)), "default"));
  }
}
