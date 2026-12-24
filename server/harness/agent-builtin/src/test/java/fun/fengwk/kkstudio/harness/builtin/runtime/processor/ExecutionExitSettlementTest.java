package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ThreadProcessorTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.builtin.runtime.processor.ToolProcessorTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport;
import fun.fengwk.kkstudio.harness.builtin.runtime.processor.ToolProcessorTestSupport.FakeRun;
import fun.fengwk.kkstudio.harness.builtin.runtime.processor.ToolProcessorTestSupport.Fixture;
import fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionLifecycle;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 执行代次退出确认必须由真实 body/finally 路径完成，确认前不得交付 Join。 */
class ExecutionExitSettlementTest {

  @Test
  void failedToolContinuationIsNotSettledByStudioExit() throws Exception {
    // 测试意图：失败 Tool 的 TURN_END 是 continueModel 义务，真实 finally 确认后 Join 仍不交付，只保留 THREAD Work 供续作。
    Fixture fixture = ToolProcessorTestSupport.childFixture(false, 1);
    try (AutoCloseable scheduler = schedulerCleanup(fixture.scheduler);
        AutoCloseable fixtureProcessor = fixture.processor) {
      fixture.gateway.queuePreflightAllow();
      FakeRun delegate =
          fixture.gateway.queueRun(
              progress ->
                  new ToolGateway.Failed(new ToolInvocationError("FAILED", "failed"), false));
      Held held = holdClose(delegate);
      try (AutoCloseable execution = executionCleanup(held, delegate, "tool execution must exit")) {
        fixture.gateway.admitResults.clear();
        fixture.gateway.queueAdmit(new ToolGateway.Admitted(held.run()));
        HarnessRuntime runtime = runtime(fixture);
        UUID leafId = fixture.baseline.threadId();
        UUID parentId = parentOf(fixture.store, leafId);
        UUID joinId = UUID.randomUUID();
        insertAppliedJoin(fixture.store, leafId, joinId);
        assertEquals(
            ProcessResult.STARTED,
            fixture.processor.process(
                ToolProcessorTestSupport.claim(fixture.store, fixture.toolInvocationId, NOW)));
        assertTrue(
            held.closeEntered().await(5, TimeUnit.SECONDS), "body returned and close is held");
        driveTerminal(fixture, leafId);
        EntryPath closed =
            fixture.store.transaction(
                tx -> tx.entries().loadPath(tx.threads().find(leafId).orElseThrow().headEntryId()));
        assertTrue(
            closed.head().payload() instanceof TurnEndPayload end && end.continueModel(),
            () -> "head=" + closed.head().payload().type() + " payload=" + closed.head().payload());
        assertFalse(runtime.findJoin(joinId).orElseThrow().matched());
        assertEquals(1, runtime.getThreadSnapshot(leafId).unconfirmedExecutions().size());
        assertEquals(
            ThreadRuntimeStatus.EXIT_PENDING, runtime.getThreadSnapshot(leafId).runtimeStatus());
        UUID executionId =
            fixture.store.transaction(
                tx -> tx.exits().loadUnconfirmed(leafId).get(0).executionId());
        long versionBeforeExit = version(fixture.store, leafId);

        held.release().countDown();
        assertTrue(delegate.executionThread.join(Duration.ofSeconds(5)), "execution thread exits");

        assertFalse(runtime.findJoin(joinId).orElseThrow().matched());
        assertEquals(0, notificationCount(fixture.store, parentId));
        assertEquals(versionBeforeExit + 1, version(fixture.store, leafId));
        assertEquals(
            ExecutionExitState.STUDIO_EXITED,
            fixture.store.transaction(tx -> tx.exits().find(executionId).orElseThrow().state()));
        assertEquals(
            ThreadRuntimeStatus.RUNNING, runtime.getThreadSnapshot(leafId).runtimeStatus());
        Optional<Work> continuation =
            fixture.store.transaction(
                tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, leafId)));
        assertTrue(continuation.isPresent(), "continueModel obligation must request THREAD work");
      }
    }
  }

  @Test
  void stoppingTheTreeKeepsAllJoinsUntilTheEnteredToolExitsAndThenSettlesEachLevelOnce()
      throws Exception {
    // 测试意图：三层整树 Stop 后叶子执行体未退出时两层 Join 都不交付；真实 finally 确认后自底向上各通知一次，且不启动模型。
    Fixture fixture = ToolProcessorTestSupport.childFixture(false, 2);
    try (AutoCloseable scheduler = schedulerCleanup(fixture.scheduler);
        AutoCloseable fixtureProcessor = fixture.processor) {
      fixture.gateway.queuePreflightAllow();
      FakeRun delegate =
          fixture.gateway.queueRun(
              progress ->
                  new ToolGateway.Failed(new ToolInvocationError("FAILED", "failed"), false));
      Held held = holdClose(delegate);
      try (AutoCloseable execution = executionCleanup(held, delegate, "tool execution must exit")) {
        fixture.gateway.admitResults.clear();
        fixture.gateway.queueAdmit(new ToolGateway.Admitted(held.run()));
        HarnessRuntime runtime = runtime(fixture);
        UUID leafId = fixture.baseline.threadId();
        UUID parentId = parentOf(fixture.store, leafId);
        UUID rootId =
            fixture.store.transaction(tx -> tx.threads().find(leafId).orElseThrow().rootThreadId());
        UUID leafJoinId = UUID.randomUUID();
        UUID parentJoinId = UUID.randomUUID();
        insertAppliedJoin(fixture.store, leafId, leafJoinId);
        insertAppliedJoin(fixture.store, parentId, parentJoinId);
        assertEquals(
            ProcessResult.STARTED,
            fixture.processor.process(
                ToolProcessorTestSupport.claim(fixture.store, fixture.toolInvocationId, NOW)));
        assertTrue(
            held.closeEntered().await(5, TimeUnit.SECONDS), "body returned and close is held");

        long rootVersion = runtime.getThreadSnapshot(rootId).thread().version();
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(rootId, TestIds.id(71), rootVersion)));

        assertFalse(runtime.findJoin(leafJoinId).orElseThrow().matched());
        assertFalse(runtime.findJoin(parentJoinId).orElseThrow().matched());
        assertEquals(0, notificationCount(fixture.store, parentId));
        assertEquals(0, notificationCount(fixture.store, rootId));
        assertEquals(
            ThreadExecutionControl.STOPPED,
            runtime.getThreadSnapshot(leafId).thread().executionControl());
        assertEquals(
            ThreadRuntimeStatus.EXIT_PENDING, runtime.getThreadSnapshot(leafId).runtimeStatus());
        long leafVersionAfterStop = version(fixture.store, leafId);
        long rootVersionAfterStop = version(fixture.store, rootId);

        held.release().countDown();
        assertTrue(delegate.executionThread.join(Duration.ofSeconds(5)), "execution thread exits");

        assertTrue(runtime.findJoin(leafJoinId).orElseThrow().matched());
        assertTrue(runtime.findJoin(parentJoinId).orElseThrow().matched());
        assertEquals(1, notificationCount(fixture.store, parentId));
        assertEquals(1, notificationCount(fixture.store, rootId));
        assertEquals(leafVersionAfterStop + 1, version(fixture.store, leafId));
        assertEquals(rootVersionAfterStop + 1, version(fixture.store, rootId));
        assertFalse(
            fixture.store.<Boolean>transaction(
                tx ->
                    ThreadInputDemand.hasUnconsumedNotification(
                        tx, tx.threads().find(parentId).orElseThrow())));
        assertFalse(
            fixture.store.<Boolean>transaction(
                tx ->
                    ThreadInputDemand.hasUnconsumedNotification(
                        tx, tx.threads().find(rootId).orElseThrow())));
        assertEquals(ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(parentId).runtimeStatus());
        assertEquals(ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(rootId).runtimeStatus());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stopAfterHeldToolCloseKeepsTheGenerationUnconfirmedOnlyWhenExitPersistenceFails(
      boolean failConfirm) throws Exception {
    // 测试意图：真实 Tool body 已返回、close 被 latch 挡住时 Stop 封账；释放后 close 成功但退出确认持久化失败，
    // 该代次必须保留 UNCONFIRMED（RUNNING/Join 未交付/父无通知）；同一路径不注入故障时正常收敛。
    Fixture fixture = ToolProcessorTestSupport.childFixture(false, 1);
    try (AutoCloseable scheduler = schedulerCleanup(fixture.scheduler);
        AutoCloseable fixtureProcessor = fixture.processor) {
      fixture.gateway.queuePreflightAllow();
      FakeRun delegate =
          fixture.gateway.queueRun(
              progress ->
                  new ToolGateway.Cancelled(new ToolInvocationError("CANCELLED", "cancelled")));
      Held held = holdClose(delegate);
      AtomicInteger confirmAttempts = new AtomicInteger();
      HarnessStore processorStore =
          ExecutionExitFailureStore.wrapping(fixture.store, confirmAttempts, failConfirm);
      try (ExitLogCapture exitLogs = ExitLogCapture.attach(ExecutionLifecycle.class);
          ToolProcessor processor =
              new ToolProcessor(
                  processorStore,
                  fixture.gateway,
                  fixture.sink,
                  new ToolProcessorConfig(
                      ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                      () -> ToolProcessorTestSupport.NO_RETRY,
                      ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                      ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                      ToolProcessorTestSupport.REATTACH_WINDOW),
                  fixture.clock,
                  fixture.scheduler,
                  Runnable::run,
                  ToolProcessorTestSupport.testLifecycle(processorStore, fixture.clock),
                  TestExecutionExitConfirmer.create(processorStore, fixture.clock),
                  ToolProcessorTestSupport.STABLE_MATERIALIZER,
                  BuiltinTestTransactions.builtinRegistry(),
                  (identity, request) -> Optional.empty());
          AutoCloseable execution =
              executionCleanup(held, delegate, "released tool execution must exit in cleanup")) {
        fixture.gateway.admitResults.clear();
        fixture.gateway.queueAdmit(new ToolGateway.Admitted(held.run()));
        HarnessRuntime runtime =
            new HarnessRuntime(
                fixture.store,
                new DriverRegistry(
                    List.of(
                        HarnessRuntimeTestSupport.driver(
                            fixture.store,
                            (threadId,
                                rootSessionId,
                                candidatePath,
                                preparation,
                                preparationJson) -> null))),
                () -> new CompactionConfig(20_000),
                ignored -> {},
                processor::cancel,
                ignored -> {});
        UUID leafId = fixture.baseline.threadId();
        UUID parentId = parentOf(fixture.store, leafId);
        UUID joinId = UUID.randomUUID();
        insertAppliedJoin(fixture.store, leafId, joinId);
        UUID executionId = null;
        assertEquals(
            ProcessResult.STARTED,
            processor.process(
                ToolProcessorTestSupport.claim(fixture.store, fixture.toolInvocationId, NOW)));
        assertTrue(
            held.closeEntered().await(5, TimeUnit.SECONDS), "body returned and close is held");
        assertEquals(0, delegate.closes.get(), "close is still held after the real body returned");
        executionId =
            fixture.store.transaction(
                tx -> tx.exits().loadUnconfirmed(leafId).get(0).executionId());
        assertEquals(0, confirmAttempts.get(), "Stop must not attempt exit confirmation");
        ThreadSnapshot before = runtime.getThreadSnapshot(leafId);
        assertEquals(ThreadRuntimeStatus.RUNNING, before.runtimeStatus());
        assertFalse(runtime.findJoin(joinId).orElseThrow().matched());
        assertEquals(0, notificationCount(fixture.store, parentId));

        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(leafId, TestIds.id(71), before.thread().version())));

        assertTrue(
            fixture.store.transaction(tx -> tx.tools().find(fixture.toolInvocationId)).isEmpty(),
            "Stop deletes the terminal Tool invocation");
        assertTrue(
            fixture
                .store
                .transaction(
                    tx ->
                        tx.work()
                            .find(new WorkTarget(WorkTargetType.TOOL, fixture.toolInvocationId)))
                .isEmpty());
        UUID heldExecutionId = executionId;
        assertEquals(
            ExecutionExitState.UNCONFIRMED,
            fixture.store.transaction(
                tx -> tx.exits().find(heldExecutionId).orElseThrow().state()));
        assertEquals(
            ThreadRuntimeStatus.EXIT_PENDING, runtime.getThreadSnapshot(leafId).runtimeStatus());
        assertFalse(runtime.findJoin(joinId).orElseThrow().matched());
        assertEquals(0, notificationCount(fixture.store, parentId));

        held.release().countDown();
        assertTrue(
            delegate.executionThread.join(Duration.ofSeconds(5)),
            "released tool execution must exit, including exit confirmation");
        assertEquals(1, delegate.closes.get(), "successful close runs exactly once");
        assertEquals(1, confirmAttempts.get(), "exactly one exit confirmation persistence attempt");
        ThreadSnapshot after = runtime.getThreadSnapshot(leafId);
        ThreadJoin join = runtime.findJoin(joinId).orElseThrow();
        ExecutionExitState state =
            fixture.store.transaction(tx -> tx.exits().find(heldExecutionId).orElseThrow().state());
        if (failConfirm) {
          assertAll(
              () ->
                  assertEquals(
                      ExecutionExitState.UNCONFIRMED,
                      state,
                      "failed confirmation must preserve the exit fact"),
              () -> assertEquals(ThreadRuntimeStatus.EXIT_PENDING, after.runtimeStatus()),
              () -> assertEquals(ThreadExecutionControl.STOPPED, after.thread().executionControl()),
              () -> assertFalse(join.matched(), "unconfirmed exit must withhold the join"),
              () -> assertEquals(0, notificationCount(fixture.store, parentId)));
          exitLogs.assertSingleSafeFailure(
              "local execution exit is not proven",
              "EXECUTION_EXIT",
              ExecutionExitFailureStore.InjectedPersistenceFailure.class,
              ExecutionExitFailureStore.SYNTHETIC_SECRET);
        } else {
          assertAll(
              () -> assertEquals(ExecutionExitState.STUDIO_EXITED, state),
              () -> assertEquals(ThreadRuntimeStatus.IDLE, after.runtimeStatus()),
              () -> assertEquals(ThreadExecutionControl.STOPPED, after.thread().executionControl()),
              () -> assertTrue(join.matched(), "confirmed exit delivers the withheld join"),
              () -> assertEquals(1, notificationCount(fixture.store, parentId)));
          exitLogs.assertNoFailure("cannot confirm tool execution exit");
        }
      }
    }
  }

  @Test
  void stoppedParentRejectsResumeWhileADirectChildJoinIsOpenButAcceptsSettings() throws Exception {
    // 测试意图：STOPPED 且直接子 Join 未收敛时拒绝新的恢复输入；SET 维护输入不恢复执行，因此不受此限制。
    Fixture fixture = ToolProcessorTestSupport.childFixture(false, 1);
    try (AutoCloseable scheduler = schedulerCleanup(fixture.scheduler);
        AutoCloseable fixtureProcessor = fixture.processor) {
      HarnessRuntime runtime = runtime(fixture);
      UUID leafId = fixture.baseline.threadId();
      UUID parentId = parentOf(fixture.store, leafId);
      insertAppliedJoin(fixture.store, leafId, UUID.randomUUID());
      fixture.store.transaction(
          tx -> {
            ThreadState parent = tx.threads().lock(parentId).orElseThrow();
            tx.threads()
                .update(
                    new ThreadState(
                        parent.id(),
                        parent.sessionId(),
                        parent.parentThreadId(),
                        parent.headEntryId(),
                        parent.creationRequestHash(),
                        parent.name(),
                        parent.rootThreadId(),
                        parent.yoloEnabledBy(),
                        parent.kind(),
                        parent.constraints(),
                        ThreadExecutionControl.STOPPED,
                        parent.inputThroughSequence(),
                        parent.nextCommandSequence(),
                        parent.version() + 1,
                        parent.createdAt(),
                        NOW));
            return null;
          });
      AcceptCommandsCommand resume =
          new AcceptCommandsCommand(
              new AcceptCommandsTarget.Thread(parentId),
              List.of(
                  new NewThreadCommand(
                      new UserMessageCommandPayload(AgentMessage.user("resume")),
                      TestIds.id(91),
                      ThreadCommandPayloadJsonCodec.requestHash(
                          new UserMessageCommandPayload(AgentMessage.user("resume"))))));
      DomainException rejected =
          assertThrows(
              DomainException.class,
              () -> runtime.acceptCommands(resume, AcceptancePreflight.IDENTITY));
      assertEquals(DomainErrorCode.CONFLICT, rejected.code());
      assertEquals(HarnessConflictReason.EXIT_UNCONFIRMED.name(), rejected.reason());
      ThreadState current = runtime.getThreadSnapshot(parentId).thread();
      runtime.acceptCommands(
          new AcceptCommandsCommand(
              new AcceptCommandsTarget.Thread(
                  parentId, current.headEntryId(), current.nextCommandSequence()),
              List.of(
                  new NewThreadCommand(
                      new SetExecutionCommandPayload(
                          BuiltinExecution.of(
                              UUID.nameUUIDFromBytes("test-model".getBytes(StandardCharsets.UTF_8)),
                              "default")),
                      TestIds.id(92),
                      ThreadCommandPayloadJsonCodec.requestHash(
                          new SetExecutionCommandPayload(
                              BuiltinExecution.of(
                                  UUID.nameUUIDFromBytes(
                                      "test-model".getBytes(StandardCharsets.UTF_8)),
                                  "default")))))),
          AcceptancePreflight.IDENTITY);
      assertEquals(
          ThreadExecutionControl.STOPPED,
          runtime.getThreadSnapshot(parentId).thread().executionControl());
    }
  }

  private static HarnessRuntime runtime(Fixture fixture) {
    return new HarnessRuntime(
        fixture.store,
        new DriverRegistry(
            List.of(
                HarnessRuntimeTestSupport.driver(
                    fixture.store,
                    (threadId, rootSessionId, path, preparation, preparationJson) -> null))),
        () -> new CompactionConfig(20_000),
        ignored -> {},
        fixture.processor::cancel,
        ignored -> {});
  }

  /** 有界停止 fixture 私有 scheduler，避免 ExecutorService.close 的潜在无界等待。 */
  private static AutoCloseable schedulerCleanup(ScheduledExecutorService scheduler) {
    return () -> {
      scheduler.shutdownNow();
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
    };
  }

  /** 独立释放 held close 并等待真实 worker 退出；失败作为 TWR 抑制异常，不覆盖主体失败。 */
  private static AutoCloseable executionCleanup(
      Held held, FakeRun delegate, String failureMessage) {
    return () -> {
      held.release().countDown();
      if (delegate.executionThread != null) {
        assertTrue(delegate.executionThread.join(Duration.ofSeconds(5)), failureMessage);
      }
    };
  }

  /** body 返回后挡住 close，让终态物化与 Join 观察发生在真实退出确认之前。 */
  private static Held holdClose(ToolGateway.Run delegate) {
    CountDownLatch closeEntered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ToolGateway.Run run =
        new ToolGateway.Run() {
          @Override
          public ToolGateway.Completion execute(Consumer<ToolResult> progress) {
            return delegate.execute(progress);
          }

          @Override
          public void close() {
            closeEntered.countDown();
            try {
              if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release the tool close");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(interrupted);
            }
            delegate.close();
          }
        };
    return new Held(run, closeEntered, release);
  }

  private static void driveTerminal(Fixture fixture, UUID threadId) {
    ThreadProcessor processor =
        new ThreadProcessor(
            fixture.store,
            new DriverRegistry(
                List.of(
                    HarnessRuntimeTestSupport.driver(
                        fixture.store,
                        (threadId1, rootSessionId, path, preparation, preparationJson) -> null))),
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(1), () -> new CompactionConfig(20_000)));
    ClaimedWork claim = ThreadProcessorTestSupport.claimThreadWork(fixture.store, threadId, NOW);
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
  }

  private static UUID parentOf(HarnessStore store, UUID threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow().parentThreadId());
  }

  private static long version(HarnessStore store, UUID threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow().version());
  }

  /**
   * 为子 Thread 插入一个已应用源命令与指向直接父的 NOTIFY_PARENT Join；源身份取自该 Thread 当前路径上的真实 TURN_START 与 USER 消息。
   *
   * <p>路径从 Thread 当前 head 回溯：叶子 Thread 的 head 是 assistant 结果，祖先 Thread 的 head 停在 USER 消息；两种形状都自带自有
   * TURN_START 与真实输入，因此无需按 assistant 结果回退 head。
   */
  private static void insertAppliedJoin(HarnessStore store, UUID childId, UUID joinId) {
    store.transaction(
        tx -> {
          ThreadState child = tx.threads().lock(childId).orElseThrow();
          EntryPath path = tx.entries().loadPath(child.headEntryId());
          Entry start =
              path.entries().stream()
                  .filter(
                      entry ->
                          entry.payload() instanceof TurnStartPayload turn
                              && childId.equals(turn.ownerThreadId()))
                  .findFirst()
                  .orElseThrow();
          MessagePayload input =
              path.entries().stream()
                  .filter(
                      entry ->
                          entry.payload() instanceof MessagePayload message
                              && message.message().role() == AgentMessageRole.USER)
                  .map(entry -> (MessagePayload) entry.payload())
                  .findFirst()
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "no user message on path "
                                  + path.entries().stream()
                                      .map(entry -> entry.payload().type())
                                      .toList()));
          ThreadCommand source =
              new ThreadCommand(
                  child.id(),
                  1L,
                  new UserMessageCommandPayload(input.message()),
                  tx.nextId(),
                  CREATION_REQUEST_HASH,
                  null,
                  null,
                  null,
                  NOW);
          tx.threads().update(child.reserveCommandSequences(1, NOW));
          tx.commands().insert(List.of(source));
          tx.commands().update(List.of(source.markApplied(start.id())));
          child = tx.threads().lock(child.id()).orElseThrow();
          tx.threads()
              .update(child.advanceHeadAndInputThroughSequence(child.headEntryId(), 1L, NOW));
          tx.joins()
              .insert(
                  new ThreadJoin(
                      joinId,
                      CREATION_REQUEST_HASH,
                      child.parentThreadId(),
                      child.id(),
                      1L,
                      10,
                      0L,
                      null,
                      null,
                      null,
                      NOW,
                      NOW,
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));
          return null;
        });
  }

  /** 同一通知在命令与历史 Entry 上只计一次。 */
  private static int notificationCount(HarnessStore store, UUID parentId) {
    return store.transaction(
        tx -> {
          Set<UUID> notificationIds = new HashSet<>();
          for (ThreadCommand command : loadCommandsByThread(tx, parentId)) {
            if (!command.type().isNotification()) {
              continue;
            }
            if (command.appliedEntryId() != null) {
              Entry applied = tx.entries().find(command.appliedEntryId()).orElseThrow();
              if (applied.payload() instanceof NotificationPayload notification) {
                notificationIds.add(notification.notificationId());
              }
            } else {
              notificationIds.add(
                  ((NotificationCommandPayload) command.payload()).notification().notificationId());
            }
          }
          EntryPath path =
              tx.entries().loadPath(tx.threads().find(parentId).orElseThrow().headEntryId());
          for (Entry entry : path.entries()) {
            if (entry.payload() instanceof NotificationPayload notification) {
              notificationIds.add(notification.notificationId());
            }
          }
          return notificationIds.size();
        });
  }

  private record Held(ToolGateway.Run run, CountDownLatch closeEntered, CountDownLatch release) {}
}
