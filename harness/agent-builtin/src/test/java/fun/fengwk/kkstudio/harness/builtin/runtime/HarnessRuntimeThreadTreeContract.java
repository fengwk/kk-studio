package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T2;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.assistantEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.mappedAssistantEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.modelInvocationWithRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.responseWithToolCalls;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.session;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.tooledModelRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreCallProbe.wrap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * getThreadTree：永久 parentThreadId 闭包、当前路径计数和无领域锁的单一一致快照。
 *
 * <p>跨 Session 的父子与同 Session 的无关根必须由 parentThreadId 区分，不能用 Session 成员代替执行树。
 */
public abstract class HarnessRuntimeThreadTreeContract {

  private static final Instant T3 = Instant.ofEpochMilli(4_000);

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  protected void setUp() {
    store = createStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T3, ZoneOffset.UTC));
  }

  protected abstract HarnessStore createStore();

  @Test
  protected void anyNodeReturnsTheSameParentClosureAndExcludesUnrelatedSessionRoots() {
    // 父、子、孙分属不同 Session；同 Session 的另一个根和更晚创建但 UUID 更小的兄弟必须按永久关系取舍。
    TreeFixture tree = seedCrossSessionTree(store);

    List<ThreadTreeNode> fromGrandchild = runtime.getThreadTree(tree.grandchildId());
    List<ThreadTreeNode> fromChild = runtime.getThreadTree(tree.childId());

    assertEquals(ids(fromGrandchild), ids(fromChild));
    assertEquals(ids(fromGrandchild), ids(runtime.getThreadTree(tree.rootId())));
    assertEquals(
        List.of(tree.rootId(), tree.childId(), tree.grandchildId(), tree.earlySiblingId()),
        ids(fromGrandchild));
    assertTrue(ids(fromGrandchild).stream().noneMatch(id -> id.equals(tree.unrelatedId())));
    assertEquals(List.of(tree.unrelatedId()), ids(runtime.getThreadTree(tree.unrelatedId())));
    // 尚未开始回合的空闲根不等于“已完成”。
    assertNull(runtime.getThreadTree(tree.unrelatedId()).get(0).outcome());

    ThreadTreeNode root = fromGrandchild.get(0);
    ThreadTreeNode child = fromGrandchild.get(1);
    ThreadTreeNode grandchild = fromGrandchild.get(2);
    ThreadTreeNode early = fromGrandchild.get(3);
    assertNull(root.thread().parentThreadId());
    assertEquals(tree.rootId(), early.thread().parentThreadId());
    assertEquals(tree.rootId(), child.thread().parentThreadId());
    assertEquals(tree.childId(), grandchild.thread().parentThreadId());
    // 本例只有执行父关系，没有未完成的直接 Join；Root 无本地工作和输入需求，因此为 IDLE。
    // 后代本身活跃不等于祖先有等待义务；未完成的直接 NOTIFY_PARENT Join 才会影响 WAITING 投影。
    assertEquals(ThreadRuntimeStatus.IDLE, root.status());
    assertEquals(ThreadRuntimeStatus.IDLE, early.status());
    assertEquals(ThreadRuntimeStatus.RUNNING, child.status());
    assertEquals(ThreadRuntimeStatus.RUNNING, grandchild.status());
    assertEquals(TurnEndOutcome.FAILED, early.outcome());
    assertNull(root.outcome());
    assertNull(child.outcome());
    assertEquals(1, child.metrics().turnCount());
    assertEquals(0, child.metrics().toolCallCount());
    assertEquals(1, grandchild.metrics().turnCount());
    assertEquals(1, grandchild.metrics().toolCallCount());
    assertEquals(1, early.metrics().turnCount());
    assertEquals(0, early.metrics().toolCallCount());
  }

  @Test
  protected void countsIgnoreCompactionAndStopAndResumeKeepsAccumulating() {
    // STOP/COMPACTION 不是模型工作轮；resume 后新的 INPUT 继续累加，离开当前 head 的分支不计入。
    UUID threadId = seedCountedHistory(store);

    ThreadTreeNode snapshot = runtime.getThreadTree(threadId).get(0);

    assertEquals(ThreadRuntimeStatus.IDLE, snapshot.status());
    assertEquals(TurnEndOutcome.COMPLETED, snapshot.outcome());
    assertEquals(3, snapshot.metrics().turnCount());
    assertEquals(2, snapshot.metrics().toolCallCount());
    assertEquals(0L, snapshot.thread().version());
  }

  @Test
  protected void treeQueryRetainsCompactionForHttpBoundaryFiltering() {
    UUID sessionId = TestIds.id(60);
    UUID rootId = TestIds.id(61);
    UUID compactionId = TestIds.id(62);
    UUID rootEntryId = store.transaction(tx -> insertRoot(tx, sessionId));
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  thread(
                      rootId,
                      sessionId,
                      null,
                      rootEntryId,
                      "root",
                      T0,
                      ThreadExecutionControl.RUNNABLE,
                      null));
          ThreadState subagent =
              thread(
                  compactionId,
                  sessionId,
                  rootId,
                  rootEntryId,
                  "compaction",
                  T0,
                  ThreadExecutionControl.RUNNABLE,
                  rootId);
          tx.threads()
              .insert(
                  new ThreadState(
                      subagent.id(),
                      subagent.sessionId(),
                      subagent.parentThreadId(),
                      subagent.headEntryId(),
                      subagent.creationRequestHash(),
                      subagent.name(),
                      subagent.rootThreadId(),
                      subagent.yoloEnabled(),
                      ThreadKind.COMPACTION,
                      subagent.constraints(),
                      subagent.executionControl(),
                      subagent.inputThroughSequence(),
                      subagent.nextCommandSequence(),
                      subagent.version(),
                      subagent.createdAt(),
                      subagent.updatedAt()));
          return null;
        });

    assertEquals(List.of(rootId, compactionId), ids(runtime.getThreadTree(compactionId)));
  }

  @Test
  protected void missingThreadIsNotFoundAndQueryDoesNotWrite() {
    DomainException error =
        assertThrows(DomainException.class, () -> runtime.getThreadTree(TestIds.id(999)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
    assertNull(error.reason());
    TreeFixture tree = seedCrossSessionTree(store);
    long version =
        store.transaction(tx -> tx.threads().find(tree.rootId()).orElseThrow().version());

    runtime.getThreadTree(tree.childId());

    long after = store.transaction(tx -> tx.threads().find(tree.rootId()).orElseThrow().version());
    assertEquals(version, after);
  }

  @Test
  protected void treeQueryUsesOneConsistentSnapshotWithoutDomainLocks() {
    // 所有节点与排队命令必须来自同一快照，且查询不获取领域锁。
    TreeFixture tree = seedCrossSessionTree(store);
    runtime.acceptCommands(
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.Thread(tree.earlySiblingId()),
            List.of(userMessageCommand(TestIds.id(90), "queued"))),
        AcceptancePreflight.IDENTITY);
    List<String> calls = new ArrayList<>();
    HarnessRuntime recording =
        HarnessRuntimeTestSupport.runtime(
            recordingStore(store, calls), Clock.fixed(T3, ZoneOffset.UTC));

    List<ThreadTreeNode> nodes = recording.getThreadTree(tree.grandchildId());

    assertEquals(
        List.of("readSnapshot"),
        calls.stream()
            .filter(call -> call.equals("readSnapshot") || call.equals("transaction"))
            .toList());
    assertEquals(
        List.of(tree.rootId(), tree.childId(), tree.grandchildId(), tree.earlySiblingId()),
        ids(nodes));
    List<String> queues =
        calls.stream().filter(call -> call.startsWith("commands.listQueued:")).toList();
    assertEquals(nodes.size(), queues.size());
    assertEquals(
        ids(nodes).stream().map(id -> "commands.listQueued:" + id).collect(Collectors.toSet()),
        Set.copyOf(queues));
    assertTrue(
        calls.stream()
            .noneMatch(
                call ->
                    call.contains(".lock")
                        || call.startsWith("lock")
                        || call.equals("commands.loadQueued")),
        () -> "Tree query acquired a domain lock: " + calls);

    assertEquals(
        List.of(
            ThreadRuntimeStatus.IDLE,
            ThreadRuntimeStatus.RUNNING,
            ThreadRuntimeStatus.RUNNING,
            ThreadRuntimeStatus.RUNNING),
        nodes.stream().map(ThreadTreeNode::status).toList());
    assertNull(nodes.get(3).outcome());
  }

  @Test
  protected void treeReadsTwoActiveBuiltinModelsWithoutPrivateLocks() {
    // 两个不同节点的真实活动 Model 必须在同一树快照读取，不取 Driver 私有锁。
    TreeFixture tree = seedCrossSessionTree(store);
    UUID secondThread = TestIds.id(60);
    store.transaction(
        tx ->
            insertRunningModel(
                store, tx, TestIds.id(5), secondThread, tree.rootId(), tree.rootId()));
    List<String> locks = new ArrayList<>();
    HarnessRuntime recording =
        HarnessRuntimeTestSupport.runtime(
            recordingStore(store, locks), Clock.fixed(T3, ZoneOffset.UTC));

    List<ThreadTreeNode> snapshots = recording.getThreadTree(tree.rootId());

    for (UUID id : List.of(tree.childId(), secondThread)) {
      ThreadTreeNode snapshot =
          snapshots.stream()
              .filter(item -> item.thread().id().equals(id))
              .findFirst()
              .orElseThrow();
      assertEquals(ThreadRuntimeStatus.RUNNING, snapshot.status());
      assertTrue(locks.contains("findModelInvocationByTurn:" + id));
      assertTrue(locks.stream().noneMatch("entries.loadPath"::equals));
    }
  }

  private static HarnessStore recordingStore(HarnessStore delegate, List<String> locks) {
    ThreadLocal<RecordingTransaction> active = new ThreadLocal<>();
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class, BuiltinStore.class},
            (proxy, method, args) -> {
              if (method.getDeclaringClass() == BuiltinStore.class
                  && method.getName().equals("in")) {
                RecordingTransaction recording = active.get();
                if (recording == null || recording.wrapped() != args[0]) {
                  throw new IllegalArgumentException("transaction is not owned by this test store");
                }
                // 校验原生事务归属后返回装饰视图，保留 Driver 的只读/锁拦截。
                ((BuiltinStore) delegate).in(recording.delegate());
                return (BuiltinStore.Transaction) recording.wrapped();
              }
              if (!method.getName().equals("transaction")
                  && !method.getName().equals("readSnapshot")) {
                return method.invoke(delegate, args);
              }
              @SuppressWarnings("unchecked")
              Function<HarnessStore.Transaction, ?> callback =
                  (Function<HarnessStore.Transaction, ?>) args[0];
              Function<HarnessStore.Transaction, ?> recordingCallback =
                  tx -> {
                    HarnessStore.Transaction wrapped =
                        wrap(
                            ((BuiltinStore) delegate).in(tx),
                            (call, next) -> {
                              String name = call.operation();
                              Object[] transactionArgs = call.arguments();
                              locks.add(name);
                              if (name.equals("driverStorage")
                                  && call.argument(1) == BuiltinStore.PrivateModels.class) {
                                tx.driverStorage(
                                    (String) call.argument(0), BuiltinStore.PrivateModels.class);
                                // Bind the default adapter to the probe so private calls are
                                // recorded too.
                                return InvocationHandler.invokeDefault(
                                    active.get().wrapped(),
                                    BuiltinStore.Transaction.class.getMethod("privateModels"));
                              }
                              if (name.equals("commands.listQueued")
                                  || name.equals("findModelInvocationByTurn")) {
                                locks.add(name + ":" + transactionArgs[0]);
                              }
                              if (name.startsWith("lockModel") || name.startsWith("tools.lock")) {
                                throw new AssertionError(
                                    "tree query must probe invocations: " + name);
                              }
                              if (name.startsWith("insert")
                                  || name.startsWith("update")
                                  || name.startsWith("delete")
                                  || name.endsWith(".insert")
                                  || name.endsWith(".update")
                                  || name.endsWith(".delete")
                                  || name.equals("ensureWork")
                                  || name.equals("nextId")) {
                                throw new AssertionError("tree query must not write: " + name);
                              }
                              return next.invoke();
                            });
                    active.set(new RecordingTransaction(tx, wrapped));
                    try {
                      return callback.apply(wrapped);
                    } finally {
                      active.remove();
                    }
                  };
              if (method.getName().equals("readSnapshot")) {
                locks.add("readSnapshot");
                return delegate.readSnapshot(recordingCallback);
              }
              locks.add("transaction");
              return delegate.transaction(recordingCallback);
            });
  }

  private record RecordingTransaction(
      HarnessStore.Transaction delegate, HarnessStore.Transaction wrapped) {}

  private static TreeFixture seedCrossSessionTree(HarnessStore store) {
    // 低 UUID 的兄弟后创建，验证顺序是 createdAt 再 UUID，而不是插入顺序。
    UUID rootSession = TestIds.id(1);
    UUID childSession = TestIds.id(2);
    UUID grandchildSession = TestIds.id(3);
    UUID rootId = TestIds.id(40);
    UUID childId = TestIds.id(20);
    UUID grandchildId = TestIds.id(30);
    UUID earlySiblingId = TestIds.id(10);
    UUID unrelatedId = TestIds.id(50);
    UUID rootEntryId =
        store.transaction(
            tx -> {
              UUID rootEntry = insertRoot(tx, rootSession);
              tx.threads()
                  .insert(
                      thread(
                          rootId,
                          rootSession,
                          null,
                          rootEntry,
                          "root",
                          T0,
                          ThreadExecutionControl.RUNNABLE,
                          null));
              tx.threads()
                  .insert(
                      thread(
                          unrelatedId,
                          rootSession,
                          null,
                          rootEntry,
                          "other",
                          T0,
                          ThreadExecutionControl.RUNNABLE,
                          null));
              return rootEntry;
            });
    UUID earlyEndId =
        store.transaction(
            tx -> {
              UUID end = insertFailedTurn(tx, rootSession, rootEntryId, earlySiblingId);
              tx.threads()
                  .insert(
                      thread(
                          earlySiblingId,
                          rootSession,
                          rootId,
                          end,
                          "early",
                          T2,
                          ThreadExecutionControl.RUNNABLE,
                          rootId));
              return end;
            });
    // 每次种子事务只写一个后代，避免 Thread/Model/Tool 锁序跨节点倒退。
    store.transaction(tx -> insertRunningModel(store, tx, childSession, childId, rootId, rootId));
    store.transaction(
        tx -> insertWaitingApproval(store, tx, grandchildSession, grandchildId, childId, rootId));
    return new TreeFixture(rootId, childId, grandchildId, earlySiblingId, unrelatedId, earlyEndId);
  }

  private static UUID insertRoot(HarnessStore.Transaction tx, UUID sessionId) {
    if (tx.sessions().find(sessionId).isEmpty()) {
      tx.sessions().insert(session(sessionId));
    }
    UUID rootId = tx.nextId();
    tx.entries().insert(rootEntry(rootId, sessionId));
    return rootId;
  }

  private static UUID insertFailedTurn(
      HarnessStore.Transaction tx, UUID sessionId, UUID rootEntryId, UUID ownerId) {
    UUID startId = tx.nextId();
    UUID userId = tx.nextId();
    UUID errorId = tx.nextId();
    UUID endId = tx.nextId();
    tx.entries()
        .insert(
            turn(startId, sessionId, rootEntryId, T1, TurnStartReason.INPUT, settings(), ownerId));
    tx.entries().insert(user(userId, sessionId, startId, T1));
    tx.entries().insert(error(errorId, sessionId, userId, T2));
    tx.entries()
        .insert(
            new Entry(
                endId,
                sessionId,
                errorId,
                new TurnEndPayload(
                    startId, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED, null),
                T2));
    return endId;
  }

  private static UUID insertRunningModel(
      HarnessStore store,
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      UUID parentId,
      UUID rootThreadId) {
    UUID rootId = insertRoot(tx, sessionId);
    UUID startId = tx.nextId();
    tx.entries().insert(turnStartEntry(startId, sessionId, rootId, T1, threadId));
    tx.threads()
        .insert(
            thread(
                threadId,
                sessionId,
                parentId,
                startId,
                "child",
                T1,
                ThreadExecutionControl.RUNNABLE,
                rootThreadId));
    UUID modelId = tx.nextId();
    ModelInvocation model = modelInvocation(modelId, threadId, startId, startId, T1);
    builtin(store, tx).insertModelInvocation(model);
    builtin(store, tx).updateModelInvocation(model.markRunning(T2));
    return startId;
  }

  private static UUID insertWaitingApproval(
      HarnessStore store,
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID threadId,
      UUID parentId,
      UUID rootThreadId) {
    UUID rootId = insertRoot(tx, sessionId);
    UUID startId = tx.nextId();
    UUID userId = tx.nextId();
    UUID assistantId = tx.nextId();
    tx.entries().insert(turnStartEntry(startId, sessionId, rootId, T1, threadId));
    tx.entries().insert(userMessageEntry(userId, sessionId, startId, T1));
    ModelRequestSpec request = tooledModelRequest(List.of("bash"));
    ProviderResponse response = responseWithToolCalls("call-1");
    tx.entries()
        .insert(mappedAssistantEntry(assistantId, sessionId, userId, T1, request, response));
    ThreadState thread =
        thread(
            threadId,
            sessionId,
            parentId,
            startId,
            "grand",
            T1,
            ThreadExecutionControl.RUNNABLE,
            rootThreadId);
    tx.threads().insert(thread);
    UUID modelId = tx.nextId();
    ModelInvocation model =
        modelInvocationWithRequest(modelId, threadId, startId, startId, request, T1);
    builtin(store, tx).insertModelInvocation(model);
    ModelInvocation succeeded = model.markRunning(T2).succeed(response, null, T2);
    builtin(store, tx).updateModelInvocation(model.markRunning(T2));
    builtin(store, tx).updateModelInvocation(succeeded);
    builtin(store, tx).updateModelInvocation(succeeded.attachResultEntry(assistantId, T2));
    UUID toolId = tx.nextId();
    ToolInvocation ready = toolInvocation(toolId, threadId, startId, assistantId, 0, "call-1", T1);
    tx.tools().insert(List.of(ready));
    tx.tools().update(List.of(ready.requestApproval("need approval", T2)));
    tx.threads().update(thread.advanceHead(assistantId, T2));
    return assistantId;
  }

  private static UUID seedCountedHistory(HarnessStore store) {
    UUID sessionId = TestIds.id(1);
    UUID threadId = TestIds.id(2);
    UUID rootId = TestIds.id(3);
    UUID inputStart = TestIds.id(4);
    UUID userId = TestIds.id(5);
    UUID assistantId = TestIds.id(6);
    UUID firstResult = TestIds.id(23);
    UUID secondResult = TestIds.id(24);
    UUID inputEnd = TestIds.id(7);
    UUID abandonedStart = TestIds.id(8);
    UUID continuationStart = TestIds.id(9);
    UUID continuationAssistant = TestIds.id(10);
    UUID continuationEnd = TestIds.id(11);
    UUID compactionStart = TestIds.id(12);
    UUID compactionBody = TestIds.id(13);
    UUID compactionEnd = TestIds.id(14);
    UUID stopStart = TestIds.id(15);
    UUID stopError = TestIds.id(16);
    UUID stopEnd = TestIds.id(17);
    UUID resumeStart = TestIds.id(18);
    UUID resumeUser = TestIds.id(19);
    UUID resumeAssistant = TestIds.id(25);
    UUID resumeEnd = TestIds.id(21);
    store.transaction(
        tx -> {
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootId, sessionId));
          tx.entries()
              .insert(
                  turn(
                      inputStart,
                      sessionId,
                      rootId,
                      T1,
                      TurnStartReason.INPUT,
                      settings(),
                      threadId));
          tx.entries().insert(user(userId, sessionId, inputStart, T1));
          tx.entries()
              .insert(assistantEntry(assistantId, sessionId, userId, T1, "call-1", "call-2"));
          tx.entries()
              .insert(toolResult(firstResult, sessionId, assistantId, assistantId, 0, "call-1"));
          tx.entries()
              .insert(toolResult(secondResult, sessionId, firstResult, assistantId, 1, "call-2"));
          tx.entries()
              .insert(
                  new Entry(
                      inputEnd,
                      sessionId,
                      secondResult,
                      new TurnEndPayload(inputStart, TurnEndOutcome.COMPLETED, false, null, null),
                      T1));
          tx.entries()
              .insert(
                  turn(
                      abandonedStart,
                      sessionId,
                      inputEnd,
                      T1,
                      TurnStartReason.INPUT,
                      settings(),
                      threadId));
          tx.entries()
              .insert(
                  turn(
                      continuationStart,
                      sessionId,
                      inputEnd,
                      T1,
                      TurnStartReason.CONTINUATION,
                      settings(),
                      threadId));
          tx.entries()
              .insert(assistantEntry(continuationAssistant, sessionId, continuationStart, T2));
          tx.entries()
              .insert(
                  new Entry(
                      continuationEnd,
                      sessionId,
                      continuationAssistant,
                      new TurnEndPayload(
                          continuationStart, TurnEndOutcome.COMPLETED, false, null, null),
                      T2));
          tx.entries()
              .insert(
                  compactionTurn(
                      compactionStart, sessionId, continuationEnd, T2, threadId, userId));
          tx.entries()
              .insert(
                  new Entry(
                      compactionBody,
                      sessionId,
                      compactionStart,
                      new CompactionPayload("summary", null),
                      T2));
          tx.entries()
              .insert(
                  new Entry(
                      compactionEnd,
                      sessionId,
                      compactionBody,
                      new TurnEndPayload(
                          compactionStart, TurnEndOutcome.COMPLETED, true, null, null),
                      T2));
          tx.entries()
              .insert(
                  turn(
                      stopStart,
                      sessionId,
                      compactionEnd,
                      T2,
                      TurnStartReason.STOP,
                      settings(),
                      threadId));
          tx.entries()
              .insert(
                  new Entry(
                      stopError,
                      sessionId,
                      stopStart,
                      new AssistantErrorPayload(
                          new AssistantError(AssistantError.CANCELLED_CODE, "cancelled"), null),
                      T2));
          tx.entries()
              .insert(
                  new Entry(
                      stopEnd,
                      sessionId,
                      stopError,
                      new TurnEndPayload(
                          stopStart,
                          TurnEndOutcome.STOPPED,
                          false,
                          TurnEndReason.USER_STOP,
                          TestIds.id(20)),
                      T2));
          tx.entries()
              .insert(
                  turn(
                      resumeStart,
                      sessionId,
                      stopEnd,
                      T2,
                      TurnStartReason.INPUT,
                      settings(),
                      threadId));
          tx.entries().insert(user(resumeUser, sessionId, resumeStart, T2));
          tx.entries().insert(assistantEntry(resumeAssistant, sessionId, resumeUser, T2));
          tx.entries()
              .insert(
                  new Entry(
                      resumeEnd,
                      sessionId,
                      resumeAssistant,
                      new TurnEndPayload(resumeStart, TurnEndOutcome.COMPLETED, false, null, null),
                      T3));
          tx.threads().insert(idle(threadId, sessionId, null, resumeEnd, "counted", T0));
          return null;
        });
    return threadId;
  }

  private static Entry error(UUID id, UUID sessionId, UUID parentId, Instant createdAt) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new AssistantErrorPayload(new AssistantError("TURN_FAILED", "failed"), null),
        createdAt);
  }

  private static Entry toolResult(
      UUID id, UUID sessionId, UUID parentId, UUID assistantId, int callIndex, String toolCallId) {
    ToolResultMessageContent content =
        new ToolResultMessageContent(
            toolCallId, "bash", "bash", List.of(new TextMessageContent("ok")), false, "{}");
    return new Entry(
        id,
        sessionId,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.TOOL, List.of(content)),
            null,
            new ToolResultMetadata(
                TestIds.id(100 + callIndex),
                assistantId,
                toolCallId,
                callIndex,
                ToolResultStatus.SUCCEEDED,
                false,
                null,
                null,
                null)),
        T1);
  }

  private static Entry compactionTurn(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      UUID ownerThreadId,
      UUID cutEntryId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnStartPayload(
            TurnStartReason.COMPACTION,
            settings(),
            ownerThreadId,
            100_000,
            16_384,
            CompactionStart.pending(CompactionTrigger.MANUAL, cutEntryId),
            null),
        createdAt);
  }

  private static Entry turn(
      UUID id,
      UUID sessionId,
      UUID parentId,
      Instant createdAt,
      TurnStartReason reason,
      BranchSettings branchSettings,
      UUID ownerThreadId) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new TurnStartPayload(reason, branchSettings, ownerThreadId, 100_000, 16_384, null, null),
        createdAt);
  }

  private static Entry user(UUID id, UUID sessionId, UUID parentId, Instant createdAt) {
    return new Entry(
        id,
        sessionId,
        parentId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            null,
            null),
        createdAt);
  }

  private static ThreadState idle(
      UUID id, UUID sessionId, UUID parentId, UUID headId, String name, Instant createdAt) {
    return thread(
        id, sessionId, parentId, headId, name, createdAt, ThreadExecutionControl.RUNNABLE, null);
  }

  private static ThreadState thread(
      UUID id,
      UUID sessionId,
      UUID parentId,
      UUID headId,
      String name,
      Instant createdAt,
      ThreadExecutionControl executionControl,
      UUID rootThreadId) {
    return new ThreadState(
        id,
        sessionId,
        parentId,
        headId,
        CREATION_REQUEST_HASH,
        name,
        parentId == null ? id : rootThreadId,
        false,
        ThreadKind.SUBAGENT,
        ThreadConstraints.NONE,
        executionControl,
        0L,
        1,
        0,
        createdAt,
        createdAt);
  }

  private static List<UUID> ids(List<ThreadTreeNode> snapshots) {
    return snapshots.stream().map(snapshot -> snapshot.thread().id()).toList();
  }

  private record TreeFixture(
      UUID rootId,
      UUID childId,
      UUID grandchildId,
      UUID earlySiblingId,
      UUID unrelatedId,
      UUID earlyHeadId) {}
}
