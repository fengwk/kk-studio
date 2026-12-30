package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertReplayed;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.runtime;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedQueuedCommand;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionLifecycle;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 两态执行控制、子树 Stop 与系统通知物化的定向场景用例（对应方案验收矩阵 J2/S1/S3/N1）。
 *
 * <p>覆盖：Stop 覆盖深层运行后代且不触碰祖先/兄弟（S1）；已冻结 Join 结果不被其后子对话或 fork 改写、不重复通知（J2）； 结果在父已 STOPPED
 * 时仅物化一次且无待领取的父线程工作（S3）；已物化通知与输入水位一致，新输入只恢复目标且不重复触发（N1）。
 */
public class HarnessRuntimeThreadSemanticsScenarioTest {

  private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(5_000), ZoneOffset.UTC);

  private final InMemoryHarnessStore store = new InMemoryHarnessStore();
  private final HarnessRuntime runtime = runtime(store, CLOCK);

  /** S1：Stop 覆盖目标子树（含已冻结 Join 的深层运行后代），祖先与兄弟保持 RUNNABLE 且零 mutation。 */
  @Test
  void stopCoversRunningSubtreeWithCompletedJoinWithoutTouchingAncestorOrSibling() {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    Long middle =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long deep = createChildThread(middle, root.threadId(), root.sessionId(), root.rootEntryId());
    Long sibling =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());

    // deep 的 Join 已冻结结果（matched），Stop 不得改写它。
    seedQueuedCommand(store, deep, 1L, userMessagePayload("deep-task"), TestIds.key(30));
    Long joinId = TestIds.id(25001L);
    insertMatchedJoin(joinId, middle, deep, root.rootEntryId());
    long rootVersion = version(root.threadId());
    long siblingVersion = version(sibling);

    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(runtime, new StopCommand(middle, TestIds.key(11), 0L)));

    assertEquals(2, result.stoppedThreads().size());
    assertEquals(ThreadExecutionControl.STOPPED, executionControl(middle));
    assertEquals(ThreadExecutionControl.STOPPED, executionControl(deep));
    assertEquals(ThreadExecutionControl.RUNNABLE, executionControl(root.threadId()));
    assertEquals(ThreadExecutionControl.RUNNABLE, executionControl(sibling));
    assertEquals(rootVersion, version(root.threadId()));
    assertEquals(siblingVersion, version(sibling));
    assertEquals(root.rootEntryId(), findJoin(store, joinId).orElseThrow().terminalEntryId());
  }

  /** J2：已冻结 Join 结果不因之后的新子线程/fork 改写，也不重复通知。 */
  @Test
  void frozenJoinResultIsNotRewrittenByLaterChildActivityOrFork() {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    Long child =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long joinId = TestIds.id(25002L);
    seedQueuedCommand(store, child, 1L, userMessagePayload("task"), TestIds.key(21));
    insertJoin(joinId, root.threadId(), child, 1L);

    var stopCommand =
        TurnControlCommands.stop(runtime, new StopCommand(child, TestIds.key(12), 0L));
    StopResult stop = runtime.stopTurn(stopCommand);
    assertStopped(stop);
    ThreadJoin frozen = findJoin(store, joinId).orElseThrow();
    assertNotNull(frozen.terminalEntryId());
    Long frozenTerminal = frozen.terminalEntryId();
    Integer deliveriesBefore =
        store.transaction(tx -> loadCommandsByThread(tx, root.threadId())).size();

    // 之后的 fork（新子线程）与重放旧 Stop 都不改写冻结结果，也不产生第二条通知。
    Long forked =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    assertNotNull(forked);
    StopResult replay = runtime.stopTurn(stopCommand);
    assertReplayed(replay);
    assertEquals(frozenTerminal, findJoin(store, joinId).orElseThrow().terminalEntryId());
    assertEquals(
        deliveriesBefore,
        store.transaction(tx -> loadCommandsByThread(tx, root.threadId())).size());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void stopDuringUnsentShellDispatchSettlesParentJoin(boolean busy) {
    var root = seedBaseline(store);
    Long child =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long joinId = store.nextId();
    seedQueuedCommand(store, child, 1L, userMessagePayload("hello"), TestIds.key(21));
    insertJoin(joinId, root.threadId(), child, 1L);
    store.setRouteReadyPredicate((node, env, now) -> true);
    Long jobId = seedChildShell(child);
    var remote = mock(EnvironmentCapabilityTransport.class);
    when(remote.invoke(any(), any(), any()))
        .thenAnswer(
            ignored -> {
              var stop =
                  TurnControlCommands.stop(
                      runtime, new StopCommand(child, TestIds.key(22), version(child)));
              assertStopped(runtime.stopTurn(stop));
              assertFalse(findJoin(store, joinId).orElseThrow().matched());
              if (busy) {
                throw new EnvironmentCapabilityBusyException("outbound queue full");
              }
              throw new EnvironmentCapabilityUnavailableException("not sent");
            });

    try (var scheduler = Executors.newSingleThreadScheduledExecutor();
        var lifecycle = TestExecutionLifecycle.create(store, CLOCK);
        var processor =
            new ShellJobProcessor(
                store,
                remote,
                () -> new ProcessorLeaseConfig(Duration.ofMinutes(5), Duration.ofMinutes(1)),
                scheduler,
                Runnable::run,
                lifecycle,
                TestExecutionExitConfirmer.create(store, CLOCK),
                (tx, thread, identity) -> true)) {
      var claim =
          store.transaction(
              tx ->
                  tx.work()
                      .claimNext(
                          WorkTargetType.JOB,
                          TestIds.key(23),
                          Duration.ofMinutes(5),
                          TestIds.key(24))
                      .orElseThrow());
      assertEquals(ProcessResult.TERMINATED, processor.process(claim));
    }

    store.transaction(
        tx -> {
          assertEquals(
              ExecutionExitState.NOT_STARTED, tx.exits().find(jobId).orElseThrow().state());
          assertTrue(tx.shellJobs().find(jobId).isEmpty());
          assertTrue(tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty());
          var join = tx.joins().find(joinId).orElseThrow();
          assertNotNull(join.deliveryCommandSequence());
          assertTrue(tx.stops().findByBoundary(child, join.terminalEntryId()).isPresent());
          assertTrue(
              tx.work().find(new WorkTarget(WorkTargetType.THREAD, root.threadId())).isPresent());
          return null;
        });
  }

  private Long seedChildShell(Long childId) {
    return store.transaction(
        tx -> {
          var child = tx.threads().lock(childId).orElseThrow();
          var now = tx.now();
          var start =
              turnStartEntry(tx.nextId(), child.sessionId(), child.headEntryId(), now, childId);
          var input = userMessageEntry(tx.nextId(), child.sessionId(), start.id(), now);
          tx.entries().insert(start);
          tx.entries().insert(input);
          tx.commands().loadQueued(childId);
          tx.commands()
              .update(
                  List.of(tx.commands().find(childId, 1L).orElseThrow().markApplied(start.id())));
          tx.threads()
              .update(child.reserveCommandSequencesAdvanceHeadAndInput(1, input.id(), 1, now));
          Long jobId = tx.nextId();
          assertEquals(
              ShellJobLimits.Admission.ACCEPTED,
              StoreTestSupport.registerShellJob(
                  tx,
                  new ShellJob(
                      jobId,
                      childId,
                      start.id(),
                      EnvironmentId.of(childId),
                      "call",
                      "Build",
                      "{\"command\":\"echo ok\",\"workdir\":\"/\"}",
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

  /** S3：父停止时子结果仅物化一次，停止前的待调度工作不再可领取。 */
  @Test
  void childResultMaterializedOnceIntoStoppedParentLeavesNoClaimableWork() {
    assertStoppedParentAfterScan(
        memory ->
            assertTrue(
                memory
                    .transaction(
                        tx ->
                            tx.work()
                                .claimNext(
                                    WorkTargetType.THREAD,
                                    TestIds.key(25),
                                    Duration.ofMinutes(1),
                                    null))
                    .isEmpty()));
  }

  /** 与平台调度器测试共用 Stop 场景，扫描动作由调用方同步完成。 */
  public void assertStoppedParentAfterScan(Consumer<InMemoryHarnessStore> scan) {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    Long child =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long joinId = TestIds.id(25003L);
    seedQueuedCommand(store, child, 1L, userMessagePayload("task"), TestIds.key(22));
    insertJoin(joinId, root.threadId(), child, 1L);

    HarnessRuntimeTestSupport.seedThreadWork(store, root.threadId());
    runtime.stopRoot(root.threadId());

    ThreadJoin join = findJoin(store, joinId).orElseThrow();
    assertTrue(join.matched());
    assertNotNull(join.deliveryCommandSequence());
    assertEquals(1, notificationCount(root.threadId()));

    assertNotNull(join.terminalEntryId());
    scan.accept(store);
    store.transaction(
        tx -> {
          assertTrue(
              tx.work().find(new WorkTarget(WorkTargetType.THREAD, root.threadId())).isEmpty());
          return null;
        });
    assertEquals(ThreadExecutionControl.STOPPED, executionControl(root.threadId()));
    assertEquals(join, findJoin(store, joinId).orElseThrow());
    assertEquals(1, notificationCount(root.threadId()));
    boolean noQueuedCommands =
        store.transaction(
            tx -> {
              tx.threads().lock(root.threadId());
              return tx.commands().loadQueued(root.threadId()).isEmpty();
            });
    assertTrue(noQueuedCommands);
  }

  /** N1：物化通知与输入水位一致；显式新输入只恢复目标线程，历史通知不重复且不触发第二次交付。 */
  @Test
  void materializedNotificationStaysConsistentWithInputThroughSequenceAcrossResume() {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    Long child =
        createChildThread(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long joinId = TestIds.id(25004L);
    seedQueuedCommand(store, child, 1L, userMessagePayload("task"), TestIds.key(23));
    insertJoin(joinId, root.threadId(), child, 1L);

    runtime.stopRoot(root.threadId());
    ThreadState stopped = thread(root.threadId());
    assertEquals(ThreadExecutionControl.STOPPED, stopped.executionControl());
    // Stop 物化通知时同步推进输入水位，已消费通知不表现为待处理输入。
    assertEquals(1L, stopped.inputThroughSequence());
    assertEquals(1, notificationCount(root.threadId()));

    // 显式新 USER 输入恢复目标；通知历史不重复，水位保持已物化通知的序号。
    HarnessRuntimeTestSupport.submitUserTurn(
        runtime, root.threadId(), stopped.headEntryId(), TestIds.key(24), "resume");
    assertEquals(ThreadExecutionControl.RUNNABLE, thread(root.threadId()).executionControl());
    assertEquals(1, notificationCount(root.threadId()));
    assertEquals(1L, thread(root.threadId()).inputThroughSequence());

    // 后代随根 Stop 一次性停止，不因显式恢复目标而被复活。
    assertEquals(ThreadExecutionControl.STOPPED, executionControl(child));
  }

  private void insertMatchedJoin(Long joinId, Long parentId, Long childId, Long terminalEntryId) {
    store.transaction(
        tx -> {
          for (Long threadId : List.of(parentId, childId).stream().sorted().toList()) {
            tx.threads().lock(threadId);
          }
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          parentId,
                          1L,
                          new UserMessageCommandPayload(
                              userMessagePayload("parent-notification").message(),
                              TurnControlCommands.identity(
                                  TestIds.id(31),
                                  parentId,
                                  terminalEntryId,
                                  HarnessRuntimeTestSupport.settings()),
                              null,
                              null),
                          TestIds.key(31),
                          CREATION_REQUEST_HASH,
                          null,
                          null,
                          null,
                          T0)));
          ThreadJoin join =
              new ThreadJoin(
                  joinId,
                  parentId,
                  childId,
                  1L,
                  null,
                  null,
                  null,
                  T0,
                  T0,
                  JoinDelivery.NOTIFY_PARENT,
                  "Agent task",
                  null);
          // terminalEntryId 指向已存在的 Entry；仅验证冻结结果不被 Stop 改写。
          tx.joins().insert(join);
          tx.joins().update(join.match(terminalEntryId, null, T0).delivered(1L, T0));
          return null;
        });
  }

  private void insertJoin(Long joinId, Long parentId, Long childId, long sourceSequence) {
    store.transaction(
        tx -> {
          tx.threads().lock(childId);
          tx.joins()
              .insert(
                  new ThreadJoin(
                      joinId,
                      parentId,
                      childId,
                      sourceSequence,
                      null,
                      null,
                      null,
                      T0,
                      T0,
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));
          return null;
        });
  }

  private Long createChildThread(
      Long parentThreadId, Long rootThreadId, Long sessionId, Long headEntryId) {
    Long childId = store.nextId();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      sessionId,
                      parentThreadId,
                      headEntryId,
                      null,
                      "child-branch",
                      rootThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
    return childId;
  }

  private ThreadExecutionControl executionControl(Long threadId) {
    return thread(threadId).executionControl();
  }

  private ThreadState thread(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private long version(Long threadId) {
    return thread(threadId).version();
  }

  private int notificationCount(Long threadId) {
    return store.transaction(
        tx -> {
          ThreadState state = tx.threads().find(threadId).orElseThrow();
          EntryPath path = tx.entries().loadPath(state.headEntryId());
          int count = 0;
          for (Entry entry : path.entries()) {
            if (entry.payload() instanceof NotificationPayload) {
              count++;
            }
          }
          return count;
        });
  }
}
