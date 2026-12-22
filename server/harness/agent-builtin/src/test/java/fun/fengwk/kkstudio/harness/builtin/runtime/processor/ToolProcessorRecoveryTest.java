package fun.fengwk.kkstudio.harness.builtin.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolExecution;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolExecutionTestSupport;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ToolProcessor 恢复与生命周期行为：过期租约恢复（RUNNING）、WAITING_APPROVAL / terminal 清理、伪造 token、duplicate /
 * concurrent process、close / cancel / heartbeat 竞态、wrong target、config 校验。
 */
class ToolProcessorRecoveryTest {

  private static final UUID OLD_LEASE = UUID.randomUUID();

  private static void seedTaskJoin(
      ToolProcessorTestSupport.Fixture fixture,
      ToolProcessorTestSupport.Baseline child,
      boolean matched) {
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            fixture.toolInvocationId,
            fixture.baseline.threadId(),
            "do the work",
            "alpha",
            null,
            child.threadId(),
            "Review task",
            "call-1");
    fixture.store.transaction(
        tx -> {
          ThreadState childThread = tx.threads().lock(child.threadId()).orElseThrow();
          UserMessageCommandPayload payload =
              new UserMessageCommandPayload(AgentMessage.user("do the work"));
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          child.threadId(),
                          1L,
                          payload,
                          UUID.randomUUID(),
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          ToolProcessorTestSupport.NOW)));
          ThreadJoin join =
              new ThreadJoin(
                  fixture.toolInvocationId,
                  request.requestHash(),
                  fixture.baseline.threadId(),
                  child.threadId(),
                  1L,
                  "alpha",
                  10,
                  0L,
                  null,
                  null,
                  null,
                  ToolProcessorTestSupport.NOW,
                  ToolProcessorTestSupport.NOW,
                  JoinDelivery.SETTLE_TOOL_RESULT,
                  null,
                  "Agent task",
                  null);
          tx.joins().insert(join);
          if (matched) {
            tx.commands().loadQueued(child.threadId());
            tx.commands()
                .update(
                    List.of(
                        tx.commands()
                            .find(child.threadId(), 1L)
                            .orElseThrow()
                            .markApplied(child.turnStartEntryId())));
            UUID answerId = tx.nextId();
            tx.entries()
                .insert(
                    new Entry(
                        answerId,
                        child.sessionId(),
                        child.userEntryId(),
                        new MessagePayload(
                            new AgentMessage(
                                AgentMessageRole.ASSISTANT,
                                List.of(new TextMessageContent("child answer"))),
                            new AssistantMessageMetadata(
                                GenerationStopReason.COMPLETE,
                                new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                            null),
                        ToolProcessorTestSupport.NOW.plusMillis(3)));
            UUID terminalId = tx.nextId();
            tx.entries()
                .insert(
                    new Entry(
                        terminalId,
                        child.sessionId(),
                        answerId,
                        new TurnEndPayload(
                            child.turnStartEntryId(), TurnEndOutcome.COMPLETED, false, null, null),
                        ToolProcessorTestSupport.NOW.plusMillis(4)));
            ThreadJoin current = tx.joins().find(fixture.toolInvocationId).orElseThrow();
            tx.joins()
                .update(
                    current.match(
                        terminalId, answerId, ToolProcessorTestSupport.NOW.plusMillis(4)));
            tx.threads()
                .update(
                    childThread.advanceHead(
                        terminalId, ToolProcessorTestSupport.NOW.plusMillis(4)));
          }
          return null;
        });
  }

  private final List<ScheduledExecutorService> schedulers = new ArrayList<>();

  @AfterEach
  void stopSchedulers() throws Exception {
    schedulers.forEach(ScheduledExecutorService::shutdownNow);
  }

  /** wrong target：非 TOOL claim 直接拒绝。 */
  @Test
  void rejectsNonToolClaim() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ClaimedWork threadClaim =
        fixture
            .store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();
    assertThrows(IllegalArgumentException.class, () -> fixture.processor.process(threadClaim));
  }

  /** 新 claim 遇到租约过期的 RUNNING：UNKNOWN 保留 attempt + version+1 + THREAD wake + complete，绝不重放 Tool。 */
  @Test
  void staleRunningLeaseRecoveryTerminatesUnknownWithoutGateway() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    assertEquals(ProcessResult.TERMINATED, fixture.processor.process(recovered));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
    assertEquals(1, tool.attempt());
    assertEquals("LEASE_EXPIRED", tool.error().kind());
    assertTrue(tool.error().message().contains("Last known status: RUNNING"));
    assertTrue(tool.error().message().contains("cannot be confirmed"));
    assertEquals(0, fixture.gateway.admitCalls);
    assertEquals(
        1, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(
        2,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
    assertFalse(fixture.processor.hasActiveExecution());
  }

  /** Existing accepted Join recovers RUNNING into WAITING_CHILD without re-invoking the gateway. */
  @Test
  void runningAcceptedTaskRecoversToWaitingChildWithoutGatewayReplay() throws Exception {
    UUID childThreadId = UUID.randomUUID();
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.taskFixture(childThreadId);
    schedulers.add(fixture.scheduler);
    ToolProcessorTestSupport.Baseline child =
        ToolProcessorTestSupport.seedBareTaskChild(
            fixture.store, fixture.baseline, childThreadId, ToolProcessorTestSupport.NOW);
    seedTaskJoin(fixture, child, false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(
        ToolInvocationStatus.WAITING_CHILD,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** A Join already matched before RUNNING recovery is delivered from its frozen receipt. */
  @Test
  void matchedTaskJoinBeforeWaitingStateIsDeliveredWithoutGatewayReplay() throws Exception {
    UUID childThreadId = UUID.randomUUID();
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.taskFixture(childThreadId);
    schedulers.add(fixture.scheduler);
    ToolProcessorTestSupport.Baseline child =
        ToolProcessorTestSupport.seedBareTaskChild(
            fixture.store, fixture.baseline, childThreadId, ToolProcessorTestSupport.NOW);
    seedTaskJoin(fixture, child, true);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    ToolInvocation completed =
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.SUCCEEDED, completed.status());
    assertEquals("call-1", completed.result().toolCallId());
    assertEquals(
        "child answer", ((TextResultContent) completed.result().contents().getFirst()).text());
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** WAITING_APPROVAL 不应执行：仅在 ownership 有效时 complete TOOL Work，不 bump version、不 request THREAD。 */
  @Test
  void waitingApprovalCompletesWorkWithoutAnyMutation() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            ToolProcessorTestSupport.waitingApproval(tool, "reason", ToolProcessorTestSupport.NOW));

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool.status());
    assertTrue(tool.approval().isUndecided());
    assertEquals(0, tool.attempt());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(
        1,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** terminal 行：确保 THREAD wake 后 complete，不重复 bump version。 */
  @Test
  void terminalCleanupWakesThreadWhenResultNotLinked() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            tool.succeed(
                ToolProcessorTestSupport.successResult("call-1", new TextResultContent("ok")),
                ToolProcessorTestSupport.NOW));

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.SUCCEEDED, tool.status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(
        2,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** 恢复路径中 work 行已被删除：LOST_OWNERSHIP，无 mutation。 */
  @Test
  void recoveryWithDeletedWorkIsLost() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.deleteToolWork(fixture);

    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        1, ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).attempt());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** terminal cleanup 路径中 work 行已被删除：LOST_OWNERSHIP，无 mutation。 */
  @Test
  void terminalCleanupWithDeletedWorkIsLost() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            tool.succeed(
                ToolProcessorTestSupport.successResult("call-1", new TextResultContent("ok")),
                ToolProcessorTestSupport.NOW));
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.deleteToolWork(fixture);

    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.SUCCEEDED,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        1,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
  }

  /** 同一 JVM 内 recovery：新 token supersede 先前本地 execution 后按 durable RUNNING 恢复 UNKNOWN。 */
  @Test
  void sameJvmRecoverySupersedesStaleLocalExecution() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    try {
      assertEquals(
          ProcessResult.STARTED,
          fixture.processor.process(
              ToolProcessorTestSupport.claim(
                  fixture.store,
                  fixture.toolInvocationId,
                  ToolProcessorTestSupport.NOW,
                  UUID.randomUUID())));
      assertTrue(run.awaitExecuting());
      fixture.clock.advance(Duration.ofSeconds(61));
      ToolProcessorTestSupport.replaceToolWork(fixture, ToolProcessorTestSupport.NOW);
      ClaimedWork recovered =
          ToolProcessorTestSupport.claim(
              fixture.store, fixture.toolInvocationId, fixture.clock.instant(), UUID.randomUUID());

      assertEquals(ProcessResult.TERMINATED, fixture.processor.process(recovered));

      ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
      assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
      assertEquals(1, tool.attempt());
      assertEquals(1, fixture.gateway.admitCalls);
      assertTrue(run.awaitExited());
      // body 返回早于 finally 确认；等待整条执行线程退出后，version 才包含真实退出的递增。
      assertTrue(run.executionThread.join(Duration.ofSeconds(5)));
      assertTrue(
          fixture
              .store
              .transaction(tx -> tx.exits().loadUnconfirmed(fixture.baseline.threadId()))
              .isEmpty());
      assertEquals(
          3, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
      assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
      assertFalse(fixture.processor.hasActiveExecution());
    } finally {
      // Fixture 的 scheduler 不在本类 schedulers 集合中；中断请求、真实 runner join 和 scheduler 关闭都必须完成。
      try {
        fixture.processor.close();
      } finally {
        try {
          if (run.executionThread != null) {
            assertTrue(
                run.executionThread.join(Duration.ofSeconds(5)),
                "recovered tool execution must exit during cleanup");
          }
        } finally {
          fixture.scheduler.shutdownNow();
          assertTrue(fixture.scheduler.awaitTermination(5, TimeUnit.SECONDS));
        }
      }
    }
  }

  /** active RUNNING + 伪造不同 token 的 claim：Work-only 前置校验先拦截，合法 execution 不被 cancel。 */
  @Test
  void forgedDifferentTokenWhileActiveRunningIsLostWithoutCancelling() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    assertEquals(ProcessResult.STARTED, fixture.processor.process(claimed));

    ClaimedWork forged =
        new ClaimedWork(
            claimed.target(),
            claimed.claimedWakeVersion(),
            UUID.randomUUID(),
            claimed.leaseUntil());
    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(forged));

    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        1, ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).attempt());
    assertEquals(
        1, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(1, fixture.gateway.admitCalls);
    assertEquals(1L, run.exited.getCount(), "body must not be interrupted");
    assertTrue(fixture.processor.hasActiveExecution());
    assertEquals(
        ToolProcessorTestSupport.token(fixture.toolInvocationId),
        ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId).leaseToken());
  }

  /** 顺序重复投递同一 claim（同 token）：LOST no-op，不 cancel、不 mutation。 */
  @Test
  void duplicateSequentialProcessWithSameClaimIsLostNoOp() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);

    assertEquals(ProcessResult.STARTED, fixture.processor.process(claimed));
    long version =
        ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version();
    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        version,
        ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(1L, run.exited.getCount(), "body must not be interrupted");
    assertEquals(1, fixture.gateway.admitCalls);
    assertTrue(fixture.processor.hasActiveExecution());
  }

  /** 并发重复投递同一 claim：guard 覆盖 prepare 到 registry 插入，后到者 LOST no-op，绝不双发 Gateway。 */
  @Test
  void duplicateConcurrentProcessWithSameClaimIsLostNoOp() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    CountDownLatch inStart = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    fixture.gateway.admitHook =
        () -> {
          inStart.countDown();
          try {
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
          }
        };
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    AtomicReference<ProcessResult> first = new AtomicReference<>();
    AtomicReference<ProcessResult> second = new AtomicReference<>();
    Thread firstThread = new Thread(() -> first.set(fixture.processor.process(claimed)));
    firstThread.start();
    assertTrue(inStart.await(5, TimeUnit.SECONDS));

    Thread secondThread = new Thread(() -> second.set(fixture.processor.process(claimed)));
    secondThread.start();
    secondThread.join(5000);
    assertEquals(ProcessResult.LOST_OWNERSHIP, second.get());

    release.countDown();
    firstThread.join(5000);
    assertEquals(ProcessResult.STARTED, first.get());
    assertEquals(1, fixture.gateway.admitCalls);
    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(1L, run.exited.getCount(), "body must not be interrupted");
  }

  /** 并发不同 token：新 claim 抢占 guard 并 supersede 正在 admission 的先前 execution；先前 run 被释放且从不执行。 */
  @Test
  void concurrentNewTokenSupersedesTheAdmittingExecution() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    CountDownLatch inAdmit = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    fixture.gateway.admitHook =
        () -> {
          inAdmit.countDown();
          try {
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
          }
        };
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    fixture.gateway.queueAdmit(new ToolGateway.Busy(Duration.ofSeconds(5)));
    ClaimedWork claimedA =
        ToolProcessorTestSupport.claim(
            fixture.store,
            fixture.toolInvocationId,
            ToolProcessorTestSupport.NOW,
            UUID.randomUUID());

    AtomicReference<ProcessResult> resultA = new AtomicReference<>();
    Thread threadA = new Thread(() -> resultA.set(fixture.processor.process(claimedA)));
    threadA.start();
    assertTrue(inAdmit.await(5, TimeUnit.SECONDS));

    ToolProcessorTestSupport.replaceToolWork(fixture, ToolProcessorTestSupport.NOW);
    ClaimedWork claimedB =
        ToolProcessorTestSupport.claim(
            fixture.store,
            fixture.toolInvocationId,
            ToolProcessorTestSupport.NOW,
            UUID.randomUUID());
    fixture.gateway.admitHook = null;
    AtomicReference<ProcessResult> resultB = new AtomicReference<>();
    Thread threadB = new Thread(() -> resultB.set(fixture.processor.process(claimedB)));
    threadB.start();
    threadB.join(5000);
    release.countDown();
    threadA.join(5000);

    assertEquals(ProcessResult.RESCHEDULED, resultB.get());
    assertEquals(ProcessResult.LOST_OWNERSHIP, resultA.get());
    assertEquals(2, fixture.gateway.admitCalls);
    assertEquals(0, run.executes.get(), "the superseded run must never execute");
    assertEquals(1, run.closes.get());
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertFalse(fixture.processor.hasActiveExecution());
  }

  /** claim lease 已过期：typed LOST_OWNERSHIP，无任何 mutation。 */
  @Test
  void expiredClaimIsLostOwnershipWithoutMutation() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));

    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** Stop deleteWork 后：claim 行缺失同样 LOST_OWNERSHIP，无 mutation。 */
  @Test
  void deletedWorkClaimIsLostOwnershipWithoutMutation() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.deleteToolWork(fixture);

    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(0, fixture.gateway.admitCalls);
  }

  /** close 后拒绝新 process；close 幂等且不 shutdown 注入的 scheduler。 */
  @Test
  void closedProcessorRejectsProcessAndCloseIsIdempotent() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    assertEquals(ProcessResult.STARTED, fixture.processor.process(claimed));

    fixture.processor.close();
    fixture.processor.close();

    assertThrows(IllegalStateException.class, () -> fixture.processor.process(claimed));
    assertFalse(fixture.processor.hasActiveExecution());
    assertFalse(fixture.scheduler.isShutdown());
    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
  }

  /** close 在 admission 期间执行：工具尚未执行，run 被释放并 reschedule，不留新 execution。 */
  @Test
  void closeDuringAdmissionReleasesRunAndReschedules() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    fixture.gateway.admitHook = fixture.processor::close;
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());

    assertEquals(
        ProcessResult.RESCHEDULED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(0, run.executes.get());
    assertEquals(1, run.closes.get());
    assertFalse(fixture.processor.hasActiveExecution());
    assertEquals(1, fixture.gateway.admitCalls);
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertNull(
        ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId).leaseToken());
  }

  /** 所有权前置校验期间关闭 processor：迟到准入不得启动 Gateway，仍 owned 的 READY Work 必须重排且不留下 execution。 */
  @Test
  void closeBeforeRegistryInsertBouncesReadyWithoutStartingGateway() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);

    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holdStore =
        new Thread(
            () ->
                fixture.store.transaction(
                    ignored -> {
                      holding.countDown();
                      try {
                        release.await(10, TimeUnit.SECONDS);
                      } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                      }
                      return null;
                    }));
    holdStore.start();
    assertTrue(holding.await(5, TimeUnit.SECONDS));

    AtomicReference<ProcessResult> result = new AtomicReference<>();
    Thread processThread = new Thread(() -> result.set(fixture.processor.process(claimed)));
    processThread.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (processThread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(
        System.nanoTime() < deadline, "process must block on the store monitor (claimOwned)");

    fixture.processor.close();
    release.countDown();
    holdStore.join(5000);
    processThread.join(5000);

    assertEquals(ProcessResult.RESCHEDULED, result.get());
    assertEquals(0, fixture.gateway.admitCalls);
    assertFalse(fixture.processor.hasActiveExecution());
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).attempt());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    Work toolWork = ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId);
    assertNotNull(toolWork);
    assertEquals(
        ToolProcessorTestSupport.NOW.plus(ToolProcessorTestSupport.BUSY_FALLBACK_DELAY),
        toolWork.availableAt());
    assertNull(toolWork.leaseToken());
  }

  /** close / 本地 cancel 在 heartbeat 启动窗口内获胜：abandoned 检查拦截，不启动 Gateway，READY reschedule。 */
  @Test
  void abandonDuringHeartbeatStartupBouncesWithoutStartingGateway() throws Exception {
    AtomicReference<ToolProcessor> processorRef = new AtomicReference<>();
    AtomicReference<UUID> cancelId = new AtomicReference<>();
    ScheduledExecutorService base = ToolProcessorTestSupport.newScheduler();
    schedulers.add(base);
    ScheduledExecutorService hooked =
        (ScheduledExecutorService)
            Proxy.newProxyInstance(
                ScheduledExecutorService.class.getClassLoader(),
                new Class<?>[] {ScheduledExecutorService.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("scheduleAtFixedRate")) {
                    processorRef.get().cancel(cancelId.get());
                  }
                  return method.invoke(base, args);
                });
    ToolProcessorTestSupport.Fixture fixture =
        ToolProcessorTestSupport.fixture(
            ToolProcessorTestSupport.NO_RETRY, ToolSideEffect.READ_ONLY, false, hooked);
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    cancelId.set(fixture.toolInvocationId);
    processorRef.set(fixture.processor);
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());

    assertEquals(
        ProcessResult.RESCHEDULED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(0, fixture.gateway.admitCalls);
    assertFalse(fixture.processor.hasActiveExecution());
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    Work toolWork = ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId);
    assertEquals(
        ToolProcessorTestSupport.NOW.plus(ToolProcessorTestSupport.BUSY_FALLBACK_DELAY),
        toolWork.availableAt());
    assertNull(toolWork.leaseToken());
  }

  /** scheduler 拒绝 heartbeat 且期间 ownership 已丢：按 bounce 实际结果返回 LOST_OWNERSHIP，不调用 Gateway。 */
  @Test
  void heartbeatSchedulerRejectionWithLostWorkReturnsLostOwnership() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ScheduledExecutorService base = ToolProcessorTestSupport.newScheduler();
    schedulers.add(base);
    ScheduledExecutorService hooked =
        (ScheduledExecutorService)
            Proxy.newProxyInstance(
                ScheduledExecutorService.class.getClassLoader(),
                new Class<?>[] {ScheduledExecutorService.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("scheduleAtFixedRate")) {
                    ToolProcessorTestSupport.deleteToolWork(fixture);
                    throw new RejectedExecutionException("shutdown");
                  }
                  return method.invoke(base, args);
                });
    ToolProcessor processor =
        new ToolProcessor(
            fixture.store,
            fixture.gateway,
            fixture.sink,
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            fixture.clock,
            hooked,
            Runnable::run,
            ToolProcessorTestSupport.testLifecycle(fixture.store, fixture.clock),
            TestExecutionExitConfirmer.create(fixture.store, fixture.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER);
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());

    assertEquals(ProcessResult.LOST_OWNERSHIP, processor.process(claimed));

    assertEquals(0, fixture.gateway.admitCalls);
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).attempt());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertFalse(processor.hasActiveExecution());
  }

  /** cancel 只关闭本地执行（interrupt + heartbeat），不反写任何 durable 状态。 */
  @Test
  void cancelStopsLocalExecutionWithoutDurableWrite() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    assertEquals(
        ProcessResult.STARTED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertTrue(run.awaitExecuting());
    assertTrue(fixture.processor.cancel(fixture.toolInvocationId));
    assertTrue(run.awaitExited());
    assertFalse(fixture.processor.hasActiveExecution());
    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertTrue(fixture.sink.events.isEmpty());

    assertFalse(fixture.processor.cancel(fixture.toolInvocationId));
    assertThrows(NullPointerException.class, () -> fixture.processor.cancel(null));
  }

  /** close 取消全部本地 execution；durable 行保持 RUNNING 等待 lease 恢复。 */
  @Test
  void closeCancelsAllLocalExecutions() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.Seeded second = fixture.seedExtraTool();
    ToolProcessorTestSupport.transition(
        fixture.store,
        second.toolInvocationId(),
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.FakeRun firstRun =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    ToolProcessorTestSupport.FakeRun secondRun =
        fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    assertEquals(
        ProcessResult.STARTED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));
    assertEquals(
        ProcessResult.STARTED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, second.toolInvocationId(), ToolProcessorTestSupport.NOW)));

    assertTrue(firstRun.awaitExecuting());
    assertTrue(secondRun.awaitExecuting());
    fixture.processor.close();

    assertFalse(fixture.processor.hasActiveExecution());
    assertTrue(firstRun.awaitExited());
    assertTrue(secondRun.awaitExited());
    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        ToolInvocationStatus.RUNNING,
        ToolProcessorTestSupport.tool(fixture.store, second.toolInvocationId()).status());
  }

  /** 动态设置以 provider 注入；配置对象拒绝缺失 provider 并校验固定 reattach 窗口。 */
  @Test
  void toolProcessorConfigValidatesProvidersAndReattachWindow() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolProcessorConfig(
                null,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                null,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                null,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                null,
                ToolProcessorTestSupport.REATTACH_WINDOW));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                Duration.ZERO));
    assertThrows(
        NullPointerException.class,
        () ->
            new ToolProcessor(
                fixture.store,
                fixture.gateway,
                fixture.sink,
                null,
                fixture.clock,
                fixture.scheduler,
                Runnable::run,
                ToolProcessorTestSupport.testLifecycle(fixture.store, fixture.clock),
                TestExecutionExitConfirmer.create(fixture.store, fixture.clock),
                ToolProcessorTestSupport.STABLE_MATERIALIZER));
  }

  /** scheduler 拒绝 heartbeat 提交：视为无法维持 lease，bounce 为 RESCHEDULED 且不调用 Gateway。 */
  @Test
  void heartbeatSchedulerRejectionBouncesWithoutGatewayCall() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    ScheduledExecutorService dead = ToolProcessorTestSupport.newScheduler();
    schedulers.add(dead);
    dead.shutdownNow();
    ToolProcessor deadProcessor =
        new ToolProcessor(
            fixture.store,
            fixture.gateway,
            fixture.sink,
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            fixture.clock,
            dead,
            Runnable::run,
            ToolProcessorTestSupport.testLifecycle(fixture.store, fixture.clock),
            TestExecutionExitConfirmer.create(fixture.store, fixture.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER);
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());

    assertEquals(
        ProcessResult.RESCHEDULED,
        deadProcessor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(0, fixture.gateway.admitCalls);
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        ToolProcessorTestSupport.NOW.plus(ToolProcessorTestSupport.BUSY_FALLBACK_DELAY),
        ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId).availableAt());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
  }

  /** WAITING_APPROVAL 的 ownership 已丢失：LOST_OWNERSHIP，无 mutation。 */
  @Test
  void waitingApprovalWithLostWorkIsLost() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            ToolProcessorTestSupport.waitingApproval(tool, "reason", ToolProcessorTestSupport.NOW));
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.deleteToolWork(fixture);

    assertEquals(ProcessResult.LOST_OWNERSHIP, fixture.processor.process(claimed));

    assertEquals(
        ToolInvocationStatus.WAITING_APPROVAL,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
  }

  /** WAITING_APPROVAL 被 Stop 为 CANCELLED 后：terminal cleanup 只确保 THREAD wake 后 complete。 */
  @Test
  void cancelledWaitingApprovalCleanupWakesThread() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            ToolProcessorTestSupport.waitingApproval(tool, "reason", ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            tool.cancel(
                new ToolInvocationError("CANCELLED", "stopped"), ToolProcessorTestSupport.NOW));

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(
        ToolInvocationStatus.CANCELLED,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertEquals(
        2,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
  }

  /** 前置状态为 DENIED 决策（FAILED）：terminal cleanup 同样只确保 THREAD wake 后 complete。 */
  @Test
  void deniedTerminalCleanupWakesThread() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            ToolProcessorTestSupport.waitingApproval(tool, "reason", ToolProcessorTestSupport.NOW));
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool ->
            tool.decideApproval(
                ToolApprovalDecision.DENIED,
                id(1L),
                "actor",
                "no",
                ToolProcessorTestSupport.NOW,
                ToolProcessorTestSupport.NOW));

    assertEquals(
        ProcessResult.TERMINATED,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(
        ToolInvocationStatus.FAILED,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        2,
        ToolProcessorTestSupport.threadWork(fixture.store, fixture.baseline.threadId())
            .wakeVersion());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
  }

  /**
   * 本地 cancel 与 Stop deleteWork 同时在 heartbeat 启动窗口内获胜：不启动 Gateway；bounce 因 work 已删失败，按实际 结果返回
   * LOST_OWNERSHIP（不得无条件 RESCHEDULED）。
   */
  @Test
  void cancelWithLostWorkDuringHeartbeatStartupReturnsLost() throws Exception {
    AtomicReference<ToolProcessor> processorRef = new AtomicReference<>();
    AtomicReference<ToolProcessorTestSupport.Fixture> fixtureRef = new AtomicReference<>();
    AtomicReference<UUID> cancelId = new AtomicReference<>();
    ScheduledExecutorService base = ToolProcessorTestSupport.newScheduler();
    schedulers.add(base);
    ScheduledExecutorService hooked =
        (ScheduledExecutorService)
            Proxy.newProxyInstance(
                ScheduledExecutorService.class.getClassLoader(),
                new Class<?>[] {ScheduledExecutorService.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("scheduleAtFixedRate")) {
                    processorRef.get().cancel(cancelId.get());
                    ToolProcessorTestSupport.deleteToolWork(fixtureRef.get());
                    return null;
                  }
                  return method.invoke(base, args);
                });
    ToolProcessorTestSupport.Fixture fixture =
        ToolProcessorTestSupport.fixture(
            ToolProcessorTestSupport.NO_RETRY, ToolSideEffect.READ_ONLY, false, hooked);
    ToolProcessorTestSupport.transition(
        fixture.store,
        fixture.toolInvocationId,
        tool -> tool.markApprovalNotRequired(ToolProcessorTestSupport.NOW));
    cancelId.set(fixture.toolInvocationId);
    processorRef.set(fixture.processor);
    fixtureRef.set(fixture);
    fixture.gateway.queueRun(progress -> ToolProcessorTestSupport.blockUntilInterrupted());

    assertEquals(
        ProcessResult.LOST_OWNERSHIP,
        fixture.processor.process(
            ToolProcessorTestSupport.claim(
                fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW)));

    assertEquals(0, fixture.gateway.admitCalls);
    assertFalse(fixture.processor.hasActiveExecution());
    assertEquals(
        ToolInvocationStatus.READY,
        ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status());
    assertEquals(
        0, ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version());
    assertNull(ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId));
  }

  /** abandon 幂等：第二次调用不重复 interrupt、不重复通知 owner。 */
  @Test
  void abandonIsIdempotentAndReleasesOwnerOnce() throws Exception {
    ToolProcessorTestSupport.Fixture fixture = ToolProcessorTestSupport.fixture();
    ClaimedWork claimed =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.toApproved(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    AtomicInteger releases = new AtomicInteger();
    ToolExecution execution =
        new ToolExecution(
            fixture.store,
            fixture.sink,
            claimed,
            fixture.baseline.threadId(),
            1,
            fixture.baseline.turnStartEntryId(),
            fixture.request,
            new ToolProcessorConfig(
                ToolProcessorTestSupport.LEASE_CONFIG_PROVIDER,
                () -> ToolProcessorTestSupport.NO_RETRY,
                ToolProcessorTestSupport.PREFLIGHT_FAILURE_DELAY_PROVIDER,
                ToolProcessorTestSupport.BUSY_FALLBACK_DELAY_PROVIDER,
                ToolProcessorTestSupport.REATTACH_WINDOW),
            fixture.clock,
            fixture.scheduler,
            Runnable::run,
            ignored -> releases.incrementAndGet(),
            ToolProcessorTestSupport.testLifecycle(fixture.store, fixture.clock),
            TestExecutionExitConfirmer.create(fixture.store, fixture.clock),
            ToolProcessorTestSupport.STABLE_MATERIALIZER);
    ToolProcessorTestSupport.FakeRun run =
        new ToolProcessorTestSupport.FakeRun(
            progress -> ToolProcessorTestSupport.blockUntilInterrupted());
    assertEquals(ProcessResult.STARTED, execution.start(run));
    assertTrue(run.awaitExecuting());

    execution.abandon();
    execution.abandon();

    assertTrue(ToolExecutionTestSupport.isAbandoned(execution));
    assertEquals(1, releases.get());
    assertTrue(run.awaitExited());
  }

  /** 远端工具 RUNNING 但 exit ledger 中没有任何 REMOTE 事实：降级为 UNKNOWN 恢复，不重放。 */
  @Test
  void remoteToolRunningWithoutRemoteFactTerminatesUnknown() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    assertEquals(ProcessResult.TERMINATED, fixture.processor.process(recovered));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
    assertEquals(1, tool.attempt());
    assertEquals("LEASE_EXPIRED", tool.error().kind());
    assertEquals(0, fixture.gateway.admitCalls);
    assertEquals(0, fixture.gateway.reattachCalls);
  }

  /** 远端工具 RUNNING 但 exit ledger 存在多条 REMOTE 事实（歧义）：降级为 UNKNOWN 恢复。 */
  @Test
  void remoteToolRunningWithMultipleRemoteFactsTerminatesUnknown() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    UUID toolFactId =
        ToolProcessorTestSupport.registerOldToolExit(
                fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE)
            .executionId();
    ToolProcessorTestSupport.registerRemoteExit(
        fixture.store,
        fixture.baseline.threadId(),
        fixture.toolInvocationId,
        1,
        OLD_LEASE,
        toolFactId,
        ToolProcessorTestSupport.ENV_ID);
    ToolProcessorTestSupport.registerRemoteExit(
        fixture.store,
        fixture.baseline.threadId(),
        fixture.toolInvocationId,
        1,
        OLD_LEASE,
        toolFactId,
        ToolProcessorTestSupport.ENV_ID);
    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    assertEquals(ProcessResult.TERMINATED, fixture.processor.process(recovered));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
    assertEquals(1, tool.attempt());
    assertEquals(0, fixture.gateway.reattachCalls);
  }

  /** 远端工具 RUNNING 且 REMOTE 事实状态为 NOT_STARTED（已确定未启动）：降级为 UNKNOWN 恢复。 */
  @Test
  void remoteToolRunningWithNotStartedRemoteFactTerminatesUnknown() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    UUID toolFactId =
        ToolProcessorTestSupport.registerOldToolExit(
                fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE)
            .executionId();
    ExecutionExitFact remoteFact =
        ToolProcessorTestSupport.registerRemoteExit(
            fixture.store,
            fixture.baseline.threadId(),
            fixture.toolInvocationId,
            1,
            OLD_LEASE,
            toolFactId,
            ToolProcessorTestSupport.ENV_ID);
    TestExecutionExitConfirmer.create(fixture.store, fixture.clock)
        .confirm(remoteFact, ExecutionExitState.NOT_STARTED);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    assertEquals(ProcessResult.TERMINATED, fixture.processor.process(recovered));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
    assertEquals(0, fixture.gateway.reattachCalls);
  }

  /**
   * 远端工具 RUNNING 正常重新挂接： - 绝不重发 INVOKE（admitCalls == 0, reattachCalls == 1）； - attempt 保持不变（1）； -
   * 交付真实结果； - 旧 REMOTE 事实通过 loadRemote 原始身份确认为 REMOTE_ACKNOWLEDGED； - 旧 owner TOOL 事实保持
   * UNCONFIRMED； - 新 owner 登记的挂接 TOOL 事实以 STUDIO_EXITED 确认。
   */
  @Test
  void remoteToolRunningReattachesSuccessfullyAndConfirmsExitFacts() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ExecutionExitFact oldToolFact =
        ToolProcessorTestSupport.registerOldToolExit(
            fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE);
    ExecutionExitFact oldRemoteFact =
        ToolProcessorTestSupport.registerRemoteExit(
            fixture.store,
            fixture.baseline.threadId(),
            fixture.toolInvocationId,
            1,
            OLD_LEASE,
            oldToolFact.executionId(),
            ToolProcessorTestSupport.ENV_ID);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueReattachRun(
            progress -> {
              fixture
                  .gateway
                  .reattachExecutions
                  .getFirst()
                  .remoteExecutions()
                  .confirmExit(oldRemoteFact.executionId());
              return ToolProcessorTestSupport.succeeded("call-1");
            });

    assertEquals(ProcessResult.STARTED, fixture.processor.process(recovered));
    assertTrue(run.awaitExited());
    ToolProcessorTestSupport.awaitTrue(
        () ->
            ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status()
                == ToolInvocationStatus.SUCCEEDED,
        Duration.ofSeconds(5));
    ToolProcessorTestSupport.awaitTrue(
        () -> !fixture.processor.hasActiveExecution(), Duration.ofSeconds(5));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.SUCCEEDED, tool.status());
    assertEquals(1, tool.attempt(), "attempt must remain unchanged");
    assertEquals(0, fixture.gateway.admitCalls, "must never admit/invoke again");
    assertEquals(1, fixture.gateway.reattachCalls, "must reattach once");

    // Exit ledger facts verification
    ExecutionExitFact loadedRemote =
        fixture.store.transaction(tx -> tx.exits().find(oldRemoteFact.executionId())).orElseThrow();
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        loadedRemote.state(),
        "old remote fact must be confirmed as REMOTE_ACKNOWLEDGED");

    ExecutionExitFact loadedOldTool =
        fixture.store.transaction(tx -> tx.exits().find(oldToolFact.executionId())).orElseThrow();
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        loadedOldTool.state(),
        "old tool fact must remain UNCONFIRMED");

    List<ExecutionExitFact> allFacts =
        fixture.store.transaction(tx -> tx.exits().loadUnconfirmed(fixture.baseline.threadId()));
    assertTrue(allFacts.stream().anyMatch(f -> f.executionId().equals(oldToolFact.executionId())));

    List<ExecutionExitFact> reattachedToolFacts =
        fixture.store.transaction(
            tx ->
                tx.exits().loadUnconfirmed(fixture.baseline.threadId()).stream()
                    .filter(f -> f.kind() == ExecutionExitKind.TOOL)
                    .filter(f -> !f.executionId().equals(oldToolFact.executionId()))
                    .toList());
    assertTrue(
        reattachedToolFacts.isEmpty(), "new tool fact must have been confirmed as STUDIO_EXITED");
  }

  /** 远端工具 RUNNING 在 REMOTE 事实已是 REMOTE_ACKNOWLEDGED 时仍可正常挂接。 */
  @Test
  void remoteToolRunningReattachesWhenRemoteFactAlreadyAcknowledged() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    ExecutionExitFact oldToolFact =
        ToolProcessorTestSupport.registerOldToolExit(
            fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE);
    ExecutionExitFact oldRemoteFact =
        ToolProcessorTestSupport.registerRemoteExit(
            fixture.store,
            fixture.baseline.threadId(),
            fixture.toolInvocationId,
            1,
            OLD_LEASE,
            oldToolFact.executionId(),
            ToolProcessorTestSupport.ENV_ID);
    TestExecutionExitConfirmer.create(fixture.store, fixture.clock)
        .confirm(oldRemoteFact, ExecutionExitState.REMOTE_ACKNOWLEDGED);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueReattachRun(progress -> ToolProcessorTestSupport.succeeded("call-1"));

    assertEquals(ProcessResult.STARTED, fixture.processor.process(recovered));
    assertTrue(run.awaitExited());
    ToolProcessorTestSupport.awaitTrue(
        () ->
            ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status()
                == ToolInvocationStatus.SUCCEEDED,
        Duration.ofSeconds(5));
    ToolProcessorTestSupport.awaitTrue(
        () -> !fixture.processor.hasActiveExecution(), Duration.ofSeconds(5));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.SUCCEEDED, tool.status());
    assertEquals(1, tool.attempt());
    assertEquals(1, fixture.gateway.reattachCalls);
  }

  /** 远端工具重新挂接抛 Unavailable 异常时：仅 reschedule TOOL Work，不修改 Tool 状态，不推进 attempt。 */
  @Test
  void remoteToolRunningReschedulesWhenReattachUnavailable() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    UUID toolFactId =
        ToolProcessorTestSupport.registerOldToolExit(
                fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE)
            .executionId();
    ToolProcessorTestSupport.registerRemoteExit(
        fixture.store,
        fixture.baseline.threadId(),
        fixture.toolInvocationId,
        1,
        OLD_LEASE,
        toolFactId,
        ToolProcessorTestSupport.ENV_ID);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    fixture.gateway.queueReattach(
        new EnvironmentCapabilityUnavailableException("remote unavailable"));

    assertEquals(ProcessResult.RESCHEDULED, fixture.processor.process(recovered));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.RUNNING, tool.status(), "status must remain RUNNING");
    assertEquals(1, tool.attempt(), "attempt must remain unchanged");
    assertEquals(
        0,
        ToolProcessorTestSupport.thread(fixture.store, fixture.baseline.threadId()).version(),
        "thread version must not change");
    Work toolWork = ToolProcessorTestSupport.toolWork(fixture.store, fixture.toolInvocationId);
    assertNotNull(toolWork, "tool work must be rescheduled");
    assertNull(toolWork.leaseToken(), "tool work must not be claimed");
  }

  /** 远端工具挂接后终态为 UNKNOWN（如超时或 NOT_FOUND）：收敛为 UNKNOWN，attempt 不变。 */
  @Test
  void remoteToolRunningReattachConvergesUnknownOnGatewayUnknown() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    UUID toolFactId =
        ToolProcessorTestSupport.registerOldToolExit(
                fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE)
            .executionId();
    ToolProcessorTestSupport.registerRemoteExit(
        fixture.store,
        fixture.baseline.threadId(),
        fixture.toolInvocationId,
        1,
        OLD_LEASE,
        toolFactId,
        ToolProcessorTestSupport.ENV_ID);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueReattachRun(
            progress ->
                new ToolGateway.Unknown(
                    new ToolInvocationError("TIMEOUT", "remote capability execution timed out")));

    assertEquals(ProcessResult.STARTED, fixture.processor.process(recovered));
    assertTrue(run.awaitExited());
    ToolProcessorTestSupport.awaitTrue(
        () ->
            ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status()
                == ToolInvocationStatus.UNKNOWN,
        Duration.ofSeconds(5));
    ToolProcessorTestSupport.awaitTrue(
        () -> !fixture.processor.hasActiveExecution(), Duration.ofSeconds(5));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.UNKNOWN, tool.status());
    assertEquals(1, tool.attempt(), "attempt must remain unchanged");
    assertEquals("TIMEOUT", tool.error().kind());
  }

  /** 远端工具挂接等待期间被取消：收敛为 CANCELLED，attempt 不变。 */
  @Test
  void remoteToolRunningReattachConvergesCancelledOnGatewayCancelled() throws Exception {
    ScheduledExecutorService scheduler = ToolProcessorTestSupport.newScheduler();
    schedulers.add(scheduler);
    ToolProcessorTestSupport.Fixture fixture =
        new ToolProcessorTestSupport.Fixture(
            ToolProcessorTestSupport.NO_RETRY,
            false,
            0,
            scheduler,
            ToolProcessorTestSupport.remoteScenario(ToolSideEffect.READ_ONLY),
            false);
    ToolProcessorTestSupport.toRunning(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    UUID toolFactId =
        ToolProcessorTestSupport.registerOldToolExit(
                fixture.store, fixture.baseline.threadId(), fixture.toolInvocationId, 1, OLD_LEASE)
            .executionId();
    ToolProcessorTestSupport.registerRemoteExit(
        fixture.store,
        fixture.baseline.threadId(),
        fixture.toolInvocationId,
        1,
        OLD_LEASE,
        toolFactId,
        ToolProcessorTestSupport.ENV_ID);

    ToolProcessorTestSupport.claim(
        fixture.store, fixture.toolInvocationId, ToolProcessorTestSupport.NOW);
    fixture.clock.advance(Duration.ofSeconds(61));
    ClaimedWork recovered =
        ToolProcessorTestSupport.claim(
            fixture.store, fixture.toolInvocationId, fixture.clock.instant());

    ToolProcessorTestSupport.FakeRun run =
        fixture.gateway.queueReattachRun(
            progress ->
                new ToolGateway.Cancelled(
                    new ToolInvocationError("CANCELLED", "execution cancelled")));

    assertEquals(ProcessResult.STARTED, fixture.processor.process(recovered));
    assertTrue(run.awaitExited());
    ToolProcessorTestSupport.awaitTrue(
        () ->
            ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId).status()
                == ToolInvocationStatus.CANCELLED,
        Duration.ofSeconds(5));
    ToolProcessorTestSupport.awaitTrue(
        () -> !fixture.processor.hasActiveExecution(), Duration.ofSeconds(5));

    ToolInvocation tool = ToolProcessorTestSupport.tool(fixture.store, fixture.toolInvocationId);
    assertEquals(ToolInvocationStatus.CANCELLED, tool.status());
    assertEquals(1, tool.attempt(), "attempt must remain unchanged");
  }
}
