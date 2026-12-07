package fun.fengwk.kkstudio.harness.builtin.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 存储生命周期回归：用现有 fake resolver fixture 验证手动压缩提交的树结构、版本与祖先隔离；不证明生产模型压缩链。 */
class ManualCompactionLifecycleRegressionTest {

  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final int CONTEXT_WINDOW = 100_000;
  private static final int MAX_OUTPUT_TOKENS = 16_384;
  private static final ModelUsage USAGE =
      new ModelUsage(50_000L, 2L, 0L, 0L, Map.of(), 0L, 50_002L);
  private static final ModelCost COST =
      new ModelCost(
          "USD",
          BigDecimal.ZERO,
          BigDecimal.ZERO,
          BigDecimal.ZERO,
          BigDecimal.ZERO,
          BigDecimal.ZERO,
          BigDecimal.ZERO);

  /** 存储夹具测试：两级执行树（Root -> Child）中 Child 的手动压缩写入不改写 Root；fake resolver 不证明真实模型压缩。 */
  @Test
  void twoLevelDescendantManualCompactionAdvancesChildWithoutMutatingRoot() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    FakeTurnResolver resolver = new FakeTurnResolver();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(List.of(HarnessRuntimeTestSupport.driver(store, resolver))),
            () -> new CompactionConfig(20_000));

    TwoLevelBaseline baseline = seedTwoLevelTree(store);

    // 初始验证：祖先 Root 与后代 Child 均处于 RUNNABLE
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.rootThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.childThreadId).executionControl());

    CompactThreadResult result =
        runtime.compactThread(manualCommand(store, baseline.childThreadId));

    // (a) 后代 Child 就地推进 version 0 -> 1，执行控制保持 RUNNABLE
    assertEquals(ThreadExecutionControl.RUNNABLE, result.thread().executionControl());
    assertEquals(1L, result.thread().version());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.childThreadId).executionControl());
    assertEquals(1L, thread(store, baseline.childThreadId).version());

    // (b) 祖先 Root 不被后代活动改写：执行控制仍为 RUNNABLE，version 保持 0
    ThreadState rootAfterCompaction = thread(store, baseline.rootThreadId);
    assertEquals(ThreadExecutionControl.RUNNABLE, rootAfterCompaction.executionControl());
    assertEquals(0L, rootAfterCompaction.version());

    // (c) 同一事务中创建了子 Thread 与 THREAD work
    assertNotNull(result.childThreadId());
    assertNotNull(work(store, new WorkTarget(WorkTargetType.THREAD, result.childThreadId())));
    assertNull(work(store, new WorkTarget(WorkTargetType.THREAD, baseline.childThreadId)));
  }

  /** 存储夹具测试：三级执行树中 Leaf 的手动压缩写入不改写祖先；fake resolver 不证明真实模型压缩。 */
  @Test
  void threeLevelDescendantManualCompactionDoesNotMutateAncestors() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    FakeTurnResolver resolver = new FakeTurnResolver();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(List.of(HarnessRuntimeTestSupport.driver(store, resolver))),
            () -> new CompactionConfig(20_000));

    ThreeLevelBaseline baseline = seedThreeLevelTree(store);

    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.rootThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.middleThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.leafThreadId).executionControl());

    CompactThreadResult result = runtime.compactThread(manualCommand(store, baseline.leafThreadId));

    // (a) 叶子线程就地推进 version 0 -> 1，执行控制保持 RUNNABLE
    assertEquals(ThreadExecutionControl.RUNNABLE, result.thread().executionControl());
    assertEquals(1L, result.thread().version());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, thread(store, baseline.leafThreadId).executionControl());
    assertEquals(1L, thread(store, baseline.leafThreadId).version());

    // (b) 祖先中间节点与根节点均不被后代活动改写：保持 RUNNABLE 且 version 保持 0
    ThreadState middleAfterCompaction = thread(store, baseline.middleThreadId);
    assertEquals(ThreadExecutionControl.RUNNABLE, middleAfterCompaction.executionControl());
    assertEquals(0L, middleAfterCompaction.version());
    ThreadState rootAfterCompaction = thread(store, baseline.rootThreadId);
    assertEquals(ThreadExecutionControl.RUNNABLE, rootAfterCompaction.executionControl());
    assertEquals(0L, rootAfterCompaction.version());

    // (c) 子 Thread 与 THREAD work 存在
    assertNotNull(result.childThreadId());
    assertNotNull(work(store, new WorkTarget(WorkTargetType.THREAD, result.childThreadId())));
  }

  /** 存储夹具测试：已停止的后代仍可通过可信 runtime 命令提交维护事务且不唤醒祖先；不声称验证摘要生成链。 */
  @Test
  void stoppedChildCompactionKeepsStopAndLeavesAncestorUntouched() {
    InMemoryBuiltinHarnessStore store = new InMemoryBuiltinHarnessStore();
    FakeTurnResolver resolver = new FakeTurnResolver();
    HarnessRuntime runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(List.of(HarnessRuntimeTestSupport.driver(store, resolver))),
            () -> new CompactionConfig(20_000));

    TwoLevelBaseline baseline = seedTwoLevelTree(store);
    runtime.stop(new StopCommand(baseline.childThreadId(), UUID.randomUUID(), 0));

    runtime.compactThread(manualCommand(store, baseline.childThreadId()));

    ThreadState child = thread(store, baseline.childThreadId());
    assertEquals(ThreadExecutionControl.STOPPED, child.executionControl());
    assertNull(work(store, new WorkTarget(WorkTargetType.THREAD, baseline.childThreadId())));

    ThreadState root = thread(store, baseline.rootThreadId());
    assertEquals(ThreadExecutionControl.RUNNABLE, root.executionControl());
    assertEquals(0L, root.version());
    assertNull(work(store, new WorkTarget(WorkTargetType.THREAD, baseline.rootThreadId())));
  }

  // --- 测试脚手架与数据初始化 ---

  private record TwoLevelBaseline(UUID rootThreadId, UUID childThreadId, UUID childHeadEntryId) {}

  private record ThreeLevelBaseline(
      UUID rootThreadId, UUID middleThreadId, UUID leafThreadId, UUID leafHeadEntryId) {}

  private static CompactThreadCommand.Idle manualCommand(
      InMemoryBuiltinHarnessStore store, UUID threadId) {
    ThreadState thread = thread(store, threadId);
    var settings =
        store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()).baseSettings());
    UUID actorId = UUID.randomUUID();
    return new CompactThreadCommand.Idle(
        threadId,
        actorId,
        thread.headEntryId(),
        new TurnIdentity.AgentSnapshot(
            UUID.randomUUID(), actorId, "test", "builtin", settings, "{}"),
        new TurnIdentity.Placement(UUID.randomUUID(), "/"),
        "test-trusted-runtime-command");
  }

  private static TwoLevelBaseline seedTwoLevelTree(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID rootThreadId = tx.nextId();
          UUID childThreadId = tx.nextId();

          tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
          tx.entries()
              .insert(
                  new Entry(
                      rootEntryId,
                      sessionId,
                      null,
                      new RootPayload(HarnessRuntimeTestSupport.settings()),
                      NOW));

          // 插入 Root 线程（IDLE，无父级）
          tx.threads()
              .insert(
                  new ThreadState(
                      rootThreadId,
                      sessionId,
                      null,
                      rootEntryId,
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "root",
                      rootThreadId,
                      false,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      NOW,
                      NOW));

          // 为 Child 线程种子满足压缩条件的两个已完成 Turn（历史 token 足够）
          UUID headEntryId = seedCompactionHistory(tx, sessionId, rootEntryId, childThreadId);

          // 插入 Child 线程（IDLE，parent 指向 rootThreadId）
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      sessionId,
                      rootThreadId,
                      headEntryId,
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "child",
                      rootThreadId,
                      false,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      NOW,
                      NOW));

          return new TwoLevelBaseline(rootThreadId, childThreadId, headEntryId);
        });
  }

  private static ThreeLevelBaseline seedThreeLevelTree(InMemoryBuiltinHarnessStore store) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID rootThreadId = tx.nextId();
          UUID middleThreadId = tx.nextId();
          UUID leafThreadId = tx.nextId();

          tx.sessions().insert(new Session(sessionId, "session-" + sessionId, NOW));
          tx.entries()
              .insert(
                  new Entry(
                      rootEntryId,
                      sessionId,
                      null,
                      new RootPayload(HarnessRuntimeTestSupport.settings()),
                      NOW));

          tx.threads()
              .insert(
                  new ThreadState(
                      rootThreadId,
                      sessionId,
                      null,
                      rootEntryId,
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "root",
                      rootThreadId,
                      false,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      NOW,
                      NOW));

          tx.threads()
              .insert(
                  new ThreadState(
                      middleThreadId,
                      sessionId,
                      rootThreadId,
                      rootEntryId,
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "middle",
                      rootThreadId,
                      false,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      NOW,
                      NOW));

          UUID leafHeadEntryId = seedCompactionHistory(tx, sessionId, rootEntryId, leafThreadId);

          tx.threads()
              .insert(
                  new ThreadState(
                      leafThreadId,
                      sessionId,
                      middleThreadId,
                      leafHeadEntryId,
                      HarnessRuntimeTestSupport.CREATION_REQUEST_HASH,
                      "leaf",
                      rootThreadId,
                      false,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      NOW,
                      NOW));

          return new ThreeLevelBaseline(
              rootThreadId, middleThreadId, leafThreadId, leafHeadEntryId);
        });
  }

  private static UUID seedCompactionHistory(
      HarnessStore.Transaction tx, UUID sessionId, UUID initialParentId, UUID threadId) {
    UUID firstStartId = tx.nextId();
    UUID firstUserId = tx.nextId();
    UUID firstAssistantId = tx.nextId();
    UUID firstEndId = tx.nextId();
    UUID secondStartId = tx.nextId();
    UUID secondUserId = tx.nextId();
    UUID secondAssistantId = tx.nextId();
    UUID secondEndId = tx.nextId();

    tx.entries().insert(turnStart(firstStartId, sessionId, initialParentId, threadId));
    tx.entries()
        .insert(
            message(
                firstUserId,
                sessionId,
                firstStartId,
                userMessage("historical user " + "h".repeat(50_000)),
                null));
    tx.entries()
        .insert(
            message(
                firstAssistantId,
                sessionId,
                firstUserId,
                assistantMessage("historical assistant " + "a".repeat(50_000)),
                metadata()));
    tx.entries().insert(turnEnd(firstEndId, sessionId, firstAssistantId, firstStartId));

    tx.entries().insert(turnStart(secondStartId, sessionId, firstEndId, threadId));
    tx.entries()
        .insert(
            message(
                secondUserId,
                sessionId,
                secondStartId,
                userMessage("user asks a very long question" + "x".repeat(90_000)),
                null));
    tx.entries()
        .insert(
            message(
                secondAssistantId,
                sessionId,
                secondUserId,
                assistantMessage("assistant reply"),
                metadata()));
    tx.entries().insert(turnEnd(secondEndId, sessionId, secondAssistantId, secondStartId));

    return secondEndId;
  }

  private static Entry turnStart(UUID id, UUID sessionId, UUID parentId, UUID threadId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnStartPayload(
            TurnStartReason.INPUT,
            HarnessRuntimeTestSupport.settings(),
            threadId,
            CONTEXT_WINDOW,
            MAX_OUTPUT_TOKENS,
            null,
            null),
        NOW);
  }

  private static Entry turnEnd(UUID id, UUID sessionId, UUID parentId, UUID turnStartEntryId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, false, null, null),
        NOW);
  }

  private static Entry message(
      UUID id,
      UUID sessionId,
      UUID parentId,
      AgentMessage message,
      AssistantMessageMetadata metadata) {
    return new Entry(id, sessionId, parentId, new MessagePayload(message, metadata, null), NOW);
  }

  private static AgentMessage userMessage(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private static AgentMessage assistantMessage(String text) {
    return new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text)));
  }

  private static AssistantMessageMetadata metadata() {
    return new AssistantMessageMetadata(GenerationStopReason.COMPLETE, USAGE);
  }

  private static ThreadState thread(InMemoryBuiltinHarnessStore store, UUID threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private static Work work(InMemoryBuiltinHarnessStore store, WorkTarget target) {
    return store.transaction(tx -> tx.work().find(target).orElse(null));
  }

  private static final class FakeTurnResolver implements TurnResolver {
    @Override
    public Result resolve(
        UUID threadId, UUID rootSessionId, EntryPath path, CompactionPreparation preparation) {
      return new CompactionResolved(
          HarnessRuntimeTestSupport.executionSelection(),
          4096L,
          CONTEXT_WINDOW,
          MAX_OUTPUT_TOKENS,
          new BranchSettings("compaction", HarnessRuntimeTestSupport.executionSelection()));
    }
  }
}
