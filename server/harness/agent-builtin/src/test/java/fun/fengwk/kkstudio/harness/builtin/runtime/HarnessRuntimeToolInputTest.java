package fun.fengwk.kkstudio.harness.builtin.runtime;

import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.ASK_USER_QUESTIONNAIRE;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T2;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T3;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T5;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.T6;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.TestClock;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.ToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.approveTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.askUserModelRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.cancelTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.mappedAssistantEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.markRunningTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.modelInvocationWithRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.parkForInput;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.responseWithToolCall;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedAskUserBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedIdleParent;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedThreadAt;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.seedToolBaseline;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.setWaitingApproval;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.succeedTool;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.driver.HistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolCall;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * {@code submitToolInput}：接受冻结问卷回答、精确 replay、冲突与不适用，以及崩溃恢复语义。
 *
 * <p>测试意图按安全边界分组：（1）接受必须在同一短事务内写入结果、回执与 Thread 推进，答案按冻结问卷规范化；（2）同一提交身份 + 同一答案 是幂等
 * replay（不重复推进、不追加第二条结果），不同提交身份或不同答案是 mismatch；（3）非法答案只拒绝、绝不落库、且错误信息不回显提交值； （4）非等待目标（READY / 审批中 /
 * Stop 后 CANCELLED / 非本 Thread）一律不适用——问答与审批互不代替；（5）子树中的子 Thread 等待人工输入时，接受只推进子 Thread，父线程的运行状态与
 * durable 事实保持不动； （6）清理与损坏边界：物化后按原 Thread 精确 replay，跨 Thread 不适用，执行型结果不是回答，冻结问卷损坏时 fail closed。
 */
class HarnessRuntimeToolInputTest {

  private static void assertConflict(HarnessConflictReason reason, DomainException error) {
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(reason.name(), error.reason());
  }

  /** 符合绑定 schema（数组无下限）但违反问卷契约（至少一问）的 {@code ask_user} 参数：不可解码为冻结问卷。 */
  private static final String QUESTIONNAIRE_WITHOUT_QUESTIONS = "{\"questions\":[]}";

  private InMemoryBuiltinHarnessStore store;
  private TestClock clock;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryBuiltinHarnessStore();
    clock = new TestClock(T5);
    runtime = HarnessRuntimeTestSupport.runtime(store, clock);
  }

  // actorId / controlId 占位值由 TurnControlCommands.submission 按当前回合填充。
  private static TurnToolInputSubmissionCommand command(
      Long threadId, Long toolId, UUID submissionId, List<List<String>> answers) {
    return new TurnToolInputSubmissionCommand(
        threadId, TestIds.id(7001), TestIds.id(7002), toolId, submissionId, false, answers);
  }

  private static TurnToolInputSubmissionCommand declined(
      Long threadId, Long toolId, UUID submissionId) {
    return new TurnToolInputSubmissionCommand(
        threadId, TestIds.id(7001), TestIds.id(7002), toolId, submissionId, true, List.of());
  }

  /** 接受：结果 + 回执与 Thread 推进同事务落盘，并登记 THREAD Work 以物化结果。 */
  @Test
  void acceptedSubmissionWritesResultReceiptAndThreadWork() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(11);

    ToolInputAcceptance accepted =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime,
                command(
                    baseline.threadId(),
                    baseline.toolId(),
                    submissionId,
                    List.of(List.of("fast"), List.of("c", "a")))));

    assertEquals(baseline.threadId(), accepted.threadId());
    assertEquals(baseline.toolId(), accepted.toolInvocationId());
    assertEquals(submissionId, accepted.receipt().submissionId());
    assertEquals(
        TurnControlCommands.identity(runtime, baseline.threadId()).actorId(),
        accepted.receipt().actorId());
    assertEquals(T5, accepted.receipt().acceptedAt());
    assertFalse(accepted.materialized());
    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.SUCCEEDED, stored.status());
    // 人工作答不是执行：attempt 保持 0，且绝不携带 approval。
    assertEquals(0, stored.attempt());
    assertNull(stored.approval());
    assertNull(stored.error());
    assertFalse(stored.result().error());
    // 答案按冻结问卷规范化：多选按选项顺序、单选保持单一值。
    assertEquals("{}", stored.result().detailsJson());
    assertEquals(
        "{\"answers\":[[\"fast\"],[\"a\",\"c\"]]}",
        ((JsonResultContent) stored.result().contents().getFirst()).json());
    assertEquals(submissionId, stored.inputReceipt().submissionId());
    assertEquals(
        TurnControlCommands.identity(runtime, baseline.threadId()).actorId(),
        stored.inputReceipt().actorId());
    assertEquals(T5, stored.inputReceipt().acceptedAt());
    assertEquals(T5, stored.updatedAt());
    // baseline 推进一次 head（1），冻结等待再 +1（2），接受回答再 +1（3）。
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(3L, thread.version());
    Work threadWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .orElseThrow());
    assertEquals(1L, threadWork.wakeVersion());
    // 结果物化由 THREAD Work 驱动，不再重新请求 TOOL Work。
    assertNull(
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.TOOL, baseline.toolId()))
                    .orElse(null)));
  }

  /**
   * Scoped answer rejects a mismatched actor/turn before touching the invocation or replay path.
   */
  @Test
  void scopedSubmissionRejectsInactiveActorTurn() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    new TurnToolInputSubmissionCommand(
                        baseline.threadId(),
                        TestIds.id(71),
                        TestIds.id(72),
                        baseline.toolId(),
                        TestIds.key(73),
                        false,
                        List.of(List.of("fast"), List.of("a")))));

    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, error);
    assertEquals(
        ToolInvocationStatus.WAITING_INPUT,
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow().status()));
  }

  /** 崩溃恢复：接受已落盘但响应丢失时，同一提交身份 + 等价答案必须精确 replay 且不产生任何新事实。 */
  @Test
  void acceptedSubmissionReplaysExactlyWithoutNewFacts() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(12);
    ToolInputAcceptance accepted =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime,
                command(
                    baseline.threadId(),
                    baseline.toolId(),
                    submissionId,
                    List.of(List.of("safe"), List.of("b")))));
    clock.advance(T2);

    ToolInputAcceptance replayed =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime,
                command(
                    baseline.threadId(),
                    baseline.toolId(),
                    submissionId,
                    List.of(List.of("safe"), List.of("b")))));

    assertEquals(accepted, replayed);
    // replay 不触碰 durable 事实：acceptedAt / updatedAt / Thread version / Work 全部保持。
    assertEquals(T5, replayed.receipt().acceptedAt());
    assertFalse(replayed.materialized());
    assertEquals(
        3L,
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow()).version());
    assertEquals(
        1L,
        store
            .transaction(
                tx ->
                    tx.work()
                        .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                        .orElseThrow())
            .wakeVersion());
  }

  /** 另一个提交身份报 MISMATCH；另一个操作者 Long 不是该回合主体，同样被拒绝且不得覆盖已接受答案。 */
  @Test
  void anotherSubmissionIdentityOrActorIsRejected() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(13);
    List<List<String>> answers = List.of(List.of("fast"), List.of("a"));
    runtime.submitTurnToolInput(
        TurnControlCommands.submission(
            runtime, command(baseline.threadId(), baseline.toolId(), submissionId, answers)));

    DomainException anotherSubmission =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(), baseline.toolId(), TestIds.key(14), answers))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH, anotherSubmission);
    DomainException anotherActor =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    new TurnToolInputSubmissionCommand(
                        baseline.threadId(),
                        TestIds.id(78),
                        TurnControlCommands.identity(runtime, baseline.threadId()).controlId(),
                        baseline.toolId(),
                        submissionId,
                        false,
                        answers)));
    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, anotherActor);
    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(submissionId, stored.inputReceipt().submissionId());
    assertEquals("{}", stored.result().detailsJson());
  }

  /** 同一提交身份携带不同答案：mismatch（重试必须携带相同答案才会被接受为原回执）。 */
  @Test
  void sameSubmissionWithDifferentAnswersIsRejected() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(15);
    runtime.submitTurnToolInput(
        TurnControlCommands.submission(
            runtime,
            command(
                baseline.threadId(),
                baseline.toolId(),
                submissionId,
                List.of(List.of("fast"), List.of("a")))));

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(),
                            baseline.toolId(),
                            submissionId,
                            List.of(List.of("safe"), List.of("a"))))));

    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH, conflict);
  }

  /** 非法答案：类型化拒绝、store 不变、等待继续存在，且错误信息绝不回显提交值。 */
  @Test
  void invalidAnswersAreRejectedWithoutMutationAndWithoutLeakingValues() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    ToolInvocation waiting = parkForInput(store, baseline, T3);
    UUID submissionId = key(16);
    String secret = "secret-customer-name";

    List<List<String>> missingQuestion = List.of(List.of("fast"));
    List<List<String>> twoCustomAnswers = List.of(List.of(secret, "another"), List.of("a"));
    List<List<String>> blankAnswer = List.of(List.of("   "), List.of("a"));
    for (List<List<String>> invalid : List.of(missingQuestion, twoCustomAnswers, blankAnswer)) {
      DomainException conflict =
          assertThrows(
              DomainException.class,
              () ->
                  runtime.submitTurnToolInput(
                      TurnControlCommands.submission(
                          runtime,
                          command(baseline.threadId(), baseline.toolId(), submissionId, invalid))));
      assertConflict(HarnessConflictReason.INPUT_SUBMISSION_INVALID, conflict);
      // 拒绝只报告问题下标与原因，不回显任何提交值。
      assertFalse(conflict.getMessage().contains(secret));
    }
    assertEquals(
        waiting, store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow()));
  }

  /** 明确拒答：成功结果 {@code {"declined":true}} 并记录同样回执，绝不虚构默认答案。 */
  @Test
  void declinedSubmissionSucceedsWithDeclinedResult() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);

    ToolInputAcceptance declined =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime, declined(baseline.threadId(), baseline.toolId(), TestIds.key(17))));

    ToolInvocation stored =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    assertEquals(ToolInvocationStatus.SUCCEEDED, stored.status());
    assertFalse(stored.result().error());
    assertEquals("{}", stored.result().detailsJson());
    assertEquals(
        "{\"declined\":true}", ((JsonResultContent) stored.result().contents().getFirst()).json());
    assertEquals(key(17), declined.receipt().submissionId());
    assertEquals(key(17), stored.inputReceipt().submissionId());
  }

  /** 非等待目标一律不适用：READY、审批中、Stop 后 CANCELLED、以及不属于该 Thread 的调用。 */
  @Test
  void nonWaitingTargetsAreNotApplicable() {
    ToolBaseline ready = seedAskUserBaseline(store);
    TurnToolInputSubmissionCommand readyCommand =
        command(
            ready.threadId(),
            ready.toolId(),
            TestIds.key(18),
            List.of(List.of("fast"), List.of("a")));
    assertConflict(
        HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE,
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(runtime, readyCommand))));

    ToolBaseline approval = seedToolBaseline(store);
    setWaitingApproval(store, approval);
    TurnToolInputSubmissionCommand approvalCommand =
        command(approval.threadId(), approval.toolId(), TestIds.key(19), List.of(List.of("fast")));
    assertConflict(
        HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE,
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(runtime, approvalCommand))));

    ToolBaseline cancelled = seedAskUserBaseline(store);
    parkForInput(store, cancelled, T3);
    cancelTool(store, cancelled.toolId());
    TurnToolInputSubmissionCommand lateCommand =
        command(
            cancelled.threadId(),
            cancelled.toolId(),
            TestIds.key(20),
            List.of(List.of("fast"), List.of("a")));
    assertConflict(
        HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE,
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, lateCommand))));
    assertEquals(
        ToolInvocationStatus.CANCELLED,
        store.transaction(tx -> tx.tools().find(cancelled.toolId()).orElseThrow()).status());

    ToolBaseline foreign = seedAskUserBaseline(store);
    parkForInput(store, foreign, T3);
    TurnToolInputSubmissionCommand foreignThread =
        command(
            ready.threadId(),
            foreign.toolId(),
            TestIds.key(21),
            List.of(List.of("fast"), List.of("a")));
    assertConflict(
        HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE,
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(runtime, foreignThread))));
  }

  /** 未知 Thread / 未知调用：not applicable，而不是泄漏其他 Thread 的事实。 */
  @Test
  void unknownThreadOrInvocationIsNotApplicable() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    var identity = TurnControlCommands.identity(runtime, baseline.threadId());
    Long unknownThread = TestIds.id(22);

    DomainException unknownThreadFailure =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        identity,
                        command(
                            unknownThread,
                            baseline.toolId(),
                            TestIds.key(23),
                            List.of(List.of("fast"), List.of("a"))))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, unknownThreadFailure);

    DomainException unknownToolFailure =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        identity,
                        command(
                            baseline.threadId(),
                            TestIds.id(24),
                            TestIds.key(25),
                            List.of(List.of("fast"), List.of("a"))))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, unknownToolFailure);
  }

  /** 并发同 submissionId：恰好被接受一次，另一个请求读到的已是同一 durable 结果（不允许双写）。 */
  @Test
  void concurrentIdenticalSubmissionsAcceptExactlyOnce() throws Exception {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(26);
    TurnToolInputSubmissionCommand concurrent =
        command(
            baseline.threadId(),
            baseline.toolId(),
            submissionId,
            List.of(List.of("fast"), List.of("a")));
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<ToolInputAcceptance> first = executor.submit(() -> submitAfter(start, concurrent));
      Future<ToolInputAcceptance> second = executor.submit(() -> submitAfter(start, concurrent));
      start.countDown();
      ToolInputAcceptance firstResult = first.get(10, TimeUnit.SECONDS);
      ToolInputAcceptance secondResult = second.get(10, TimeUnit.SECONDS);
      assertEquals(firstResult, secondResult);
      assertEquals(submissionId, firstResult.receipt().submissionId());
    }
    // 恰好一次接受：Thread version 只 +1（冻结等待 2 -> 接受 3），答案只归一化一次。
    assertEquals(
        3L,
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow()).version());
    var storedResult =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow()).result();
    assertEquals("{}", storedResult.detailsJson());
    JsonNode details =
        JsonValues.readTree(((JsonResultContent) storedResult.contents().getFirst()).json());
    assertEquals("fast", details.get("answers").get(0).get(0).stringValue());
    assertNotEquals(0, details.get("answers").size());
  }

  /** 已执行成功（无回执）的调用不是人工输入：提交必须不适用，绝不把执行结果当回答。 */
  @Test
  void executedSuccessWithoutReceiptIsNotAnInputTarget() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    approveTool(store, baseline.toolId());
    markRunningTool(store, baseline.toolId());
    succeedTool(store, baseline.toolId());

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(),
                            baseline.toolId(),
                            TestIds.key(27),
                            List.of(List.of("fast"), List.of("a"))))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, conflict);
  }

  /** 冻结问卷来自 Assistant ToolCall：调用行本身不复制问卷，题库只以 argumentsJson 为事实源。 */
  @Test
  void questionnaireRemainsTheOnlyFrozenSource() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);

    ToolInvocation waiting =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());

    assertEquals(ASK_USER_QUESTIONNAIRE, waiting.call().argumentsJson());
    assertEquals("ask_user", waiting.binding().descriptor().name());
  }

  /** 提交回答只触发 THREAD Work（由 ThreadProcessor 物化结果并决策下一步），绝不直接触发 MODEL 或 TOOL Work。 */
  @Test
  void submittingAnswerRequestsOnlyThreadWorkNotModelOrToolWork() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(30);

    runtime.submitTurnToolInput(
        TurnControlCommands.submission(
            runtime,
            command(
                baseline.threadId(),
                baseline.toolId(),
                submissionId,
                List.of(List.of("fast"), List.of("a")))));

    // MODEL 与 TOOL 的工作认领均为空
    Optional<ClaimedWork> modelWork =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.between(T5, T6), null));
    assertTrue(modelWork.isEmpty());
    Optional<ClaimedWork> toolWork =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.TOOL, UUID.randomUUID(), Duration.between(T5, T6), null));
    assertTrue(toolWork.isEmpty());
    // THREAD 的工作认领存在且指向该 thread
    Optional<ClaimedWork> threadWork =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.between(T5, T6), null));
    assertTrue(threadWork.isPresent());
    assertEquals(
        new WorkTarget(WorkTargetType.THREAD, baseline.threadId()), threadWork.get().target());
  }

  /**
   * 工具结果物化（物理删除调用行、追加 Entry）后的真实重放： 同一提交身份与等价规范化答案精确 replay 且 materialized=true，不递增 Thread version
   * 与 wakeVersion； 答案按冻结问卷顺序归一化，多选选项顺序不同但规范化后相同的答案仍精确重放； 其他 submissionId、不同 actor、不同答案报
   * INPUT_SUBMISSION_MISMATCH； 未知 thread、未知 toolInvocationId 报 INPUT_SUBMISSION_NOT_APPLICABLE。
   */
  @Test
  void materializedToolResultReplaysExactlyAndRejectsMismatches() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(15);
    List<List<String>> answers = List.of(List.of("safe"), List.of("c", "b"));
    TurnToolInputSubmissionCommand originalCommand =
        command(baseline.threadId(), baseline.toolId(), submissionId, answers);

    // 1. 首次接受回答
    ToolInputAcceptance initial =
        runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, originalCommand));
    assertFalse(initial.materialized());
    assertEquals(baseline.threadId(), initial.threadId());
    assertEquals(baseline.toolId(), initial.toolInvocationId());
    assertEquals(submissionId, initial.receipt().submissionId());
    assertEquals(
        TurnControlCommands.identity(runtime, baseline.threadId()).actorId(),
        initial.receipt().actorId());
    assertEquals(T5, initial.receipt().acceptedAt());

    // 2. 模拟生产物化：读取已接受的 ToolInvocation，通过生产 mapper 构建 history payload，
    // 在单个事务内追加 Entry、推进 Thread head，并物理删除 ToolInvocation 行
    ToolInvocation acceptedTool =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    HistoryPayloadMapper mapper = new HistoryPayloadMapper();
    MessagePayload payload = mapper.toolResultPayload(acceptedTool, ImageInputTier.P1080);

    Long newEntryId = TestIds.id(50);
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          EntryPath path = tx.entries().loadPath(thread.headEntryId());
          Instant now = clock.instant();
          tx.entries()
              .insert(
                  new Entry(
                      newEntryId, path.root().sessionId(), thread.headEntryId(), payload, now));
          tx.threads().update(thread.advanceHead(newEntryId, now));
          tx.tools().lockByAssistantEntry(acceptedTool.assistantEntryId());
          tx.tools().deleteByIds(List.of(baseline.toolId()));
          return null;
        });

    // 确认 ToolInvocation 行已被删除
    assertTrue(store.transaction(tx -> tx.tools().find(baseline.toolId())).isEmpty());

    ThreadState threadBefore =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    Work workBefore =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .orElseThrow());

    // 3. 物化后用完全相同的 command 重试：必须返回 materialized=true，相同回执事实，且不产生任何 version/work 变更
    clock.advance(T6);
    ToolInputAcceptance replayed =
        runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, originalCommand));
    assertTrue(replayed.materialized());
    assertEquals(baseline.threadId(), replayed.threadId());
    assertEquals(baseline.toolId(), replayed.toolInvocationId());
    assertEquals(submissionId, replayed.receipt().submissionId());
    assertEquals(initial.receipt().actorId(), replayed.receipt().actorId());
    assertEquals(initial.receipt().acceptedAt(), replayed.receipt().acceptedAt());

    // 运行行清理后回执仍随 Entry 元数据核对决定人与幂等键，但公开历史投影绝不带出回执。
    MessagePayload storedEntry =
        (MessagePayload)
            store.transaction(tx -> tx.entries().find(newEntryId).orElseThrow().payload());
    assertEquals(initial.receipt(), storedEntry.toolResultMetadata().inputReceipt());
    var publicJson = VisibleHistory.publicPayload(storedEntry);
    assertTrue(publicJson.path("toolResultMetadata").path("inputReceipt").isNull());
    assertFalse(publicJson.toString().contains(initial.receipt().actorId().toString()));

    ThreadState threadAfter =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    Work workAfter =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .orElseThrow());
    assertEquals(threadBefore.version(), threadAfter.version());
    assertEquals(workBefore.wakeVersion(), workAfter.wakeVersion());

    // 4. 多选选项顺序不同但规范化后相同的答案（["c", "b"] vs ["b", "c"]）：规范化结果相同，成功重放
    List<List<String>> reorderedAnswers = List.of(List.of("safe"), List.of("b", "c"));
    ToolInputAcceptance reorderedReplay =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime,
                command(baseline.threadId(), baseline.toolId(), submissionId, reorderedAnswers)));
    assertTrue(reorderedReplay.materialized());
    assertEquals(initial.receipt().acceptedAt(), reorderedReplay.receipt().acceptedAt());

    // 5. 其他 submissionId、不同答案报 MISMATCH；不同 actorId 主体不匹配被拒绝
    DomainException anotherSubmission =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(), baseline.toolId(), TestIds.key(16), answers))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH, anotherSubmission);

    DomainException anotherActor =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    new TurnToolInputSubmissionCommand(
                        baseline.threadId(),
                        TestIds.id(78),
                        TurnControlCommands.identity(runtime, baseline.threadId()).controlId(),
                        baseline.toolId(),
                        submissionId,
                        false,
                        answers)));
    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, anotherActor);

    DomainException differentAnswers =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(),
                            baseline.toolId(),
                            submissionId,
                            List.of(List.of("fast"), List.of("a"))))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH, differentAnswers);

    // 6. 不拥有该物化结果的 foreign threadId -> NOT_APPLICABLE
    ToolBaseline foreignThread = seedToolBaseline(store);
    DomainException foreignConflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            foreignThread.threadId(), baseline.toolId(), submissionId, answers))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, foreignConflict);

    // 7. 从未存在过的未知 toolInvocationId -> NOT_APPLICABLE
    DomainException unknownToolConflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(baseline.threadId(), TestIds.id(99), submissionId, answers))));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, unknownToolConflict);
  }

  /**
   * 已物化结果必须在当前 Thread 的 head 路径上，且结果之前最近的 TURN_START 由该 Thread 发起；其他分支即使共享同一 Session 或包含同一 Entry
   * 也不能读取。
   */
  @Test
  void materializedResultIsNotVisibleFromOtherBranches() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    UUID submissionId = key(71);
    List<List<String>> answers = List.of(List.of("safe"), List.of("c", "b"));
    TurnToolInputSubmissionCommand originalCommand =
        command(baseline.threadId(), baseline.toolId(), submissionId, answers);
    ToolInputAcceptance initial =
        runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, originalCommand));

    Long resultEntryId = TestIds.id(72);
    materializeToolResult(baseline, resultEntryId);

    ThreadState owner =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    Entry resultEntry = store.transaction(tx -> tx.entries().find(resultEntryId).orElseThrow());
    Long beforeResultId = resultEntry.parentEntryId();
    Long branchAfterId = id(1001);
    Long branchBeforeId = id(1002);
    insertForkThread(owner, resultEntryId, branchAfterId);
    insertForkThread(owner, beforeResultId, branchBeforeId);

    for (Long foreignBranchId : List.of(branchAfterId, branchBeforeId)) {
      DomainException error =
          assertThrows(
              DomainException.class,
              () ->
                  runtime.submitTurnToolInput(
                      new TurnToolInputSubmissionCommand(
                          foreignBranchId,
                          id(2201),
                          id(2202),
                          baseline.toolId(),
                          submissionId,
                          false,
                          answers)));
      assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, error);
    }

    // 同一 Thread 自己仍能精确重放同一物化结果，证明上方拒绝来自归属校验而非记录缺失。
    ToolInputAcceptance ownerReplay =
        runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, originalCommand));
    assertTrue(ownerReplay.materialized());
    assertEquals(initial.receipt(), ownerReplay.receipt());
  }

  /** 共享父历史的子 Thread 结果只在自己的分支可达：兄弟分支与父 Thread 都看不到，子 Thread 自己的结果可被找到并核对回执。 */
  @Test
  void materializedChildResultsAreIsolatedFromParentAndSiblingForks() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    TurnToolInputSubmissionCommand originalCommand =
        command(
            baseline.threadId(),
            baseline.toolId(),
            TestIds.key(73),
            List.of(List.of("safe"), List.of("c", "b")));
    runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, originalCommand));
    materializeToolResult(baseline, TestIds.id(74));

    ThreadState parent =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath parentPath = store.transaction(tx -> tx.entries().loadPath(parent.headEntryId()));
    AssistantMessageMetadata assistantMetadata =
        parentPath.entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .filter(payload -> payload.assistantMetadata() != null)
            .findFirst()
            .orElseThrow()
            .assistantMetadata();
    Long openTurnStartId = parentPath.openTurnStart().orElseThrow().id();
    var settings =
        ((TurnStartPayload) parentPath.openTurnStart().orElseThrow().payload()).settings();
    Long turnEndId = id(1003);
    Long parentTurnEndId = closeParentTurn(parent, openTurnStartId, turnEndId);
    ThreadState closedParent =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());

    Long childA = id(1004);
    Long childB = id(1005);
    Long toolA = id(1006);
    Long toolB = id(1007);
    UUID submissionA = UUID.randomUUID();
    UUID submissionB = UUID.randomUUID();
    insertChildMaterializedTool(
        closedParent, parentTurnEndId, childA, toolA, submissionA, settings, assistantMetadata);
    insertChildMaterializedTool(
        closedParent, parentTurnEndId, childB, toolB, submissionB, settings, assistantMetadata);

    // 每个子 Thread 自己的 head 路径能找到自己的物化结果：传入不同 submissionId 时在回执比对阶段报 MISMATCH，而非 NOT_APPLICABLE。
    for (List<Long> own : List.of(List.of(childA, toolA), List.of(childB, toolB))) {
      Long childId = own.get(0);
      Long toolId = own.get(1);
      TurnToolInputSubmissionCommand wrongSubmission =
          ownTurnSubmission(childId, toolId, UUID.randomUUID());
      DomainException mismatch =
          assertThrows(DomainException.class, () -> runtime.submitTurnToolInput(wrongSubmission));
      assertConflict(HarnessConflictReason.INPUT_SUBMISSION_MISMATCH, mismatch);
    }

    // 兄弟 fork 互不可见对方分支上的结果。
    DomainException crossSibling =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    new TurnToolInputSubmissionCommand(
                        childA, id(2203), id(2204), toolB, submissionB, false, List.of())));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, crossSibling);

    // 父 Thread 当前 head 只到共享父回合结束，看不到子 Thread 结果。
    DomainException fromParent =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    new TurnToolInputSubmissionCommand(
                        baseline.threadId(),
                        id(2205),
                        id(2206),
                        toolA,
                        submissionA,
                        false,
                        List.of())));
    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, fromParent);
  }

  private void materializeToolResult(ToolBaseline baseline, Long resultEntryId) {
    ToolInvocation acceptedTool =
        store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow());
    MessagePayload payload =
        new HistoryPayloadMapper().toolResultPayload(acceptedTool, ImageInputTier.P1080);
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          EntryPath path = tx.entries().loadPath(thread.headEntryId());
          Instant now = clock.instant();
          tx.entries()
              .insert(
                  new Entry(
                      resultEntryId, path.root().sessionId(), thread.headEntryId(), payload, now));
          tx.threads().update(thread.advanceHead(resultEntryId, now));
          tx.tools().lockByAssistantEntry(acceptedTool.assistantEntryId());
          tx.tools().deleteByIds(List.of(baseline.toolId()));
          return null;
        });
  }

  private void insertForkThread(ThreadState source, Long headEntryId, Long forkThreadId) {
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      forkThreadId,
                      source.sessionId(),
                      source.rootThreadId(),
                      headEntryId,
                      null,
                      "fork-" + forkThreadId,
                      source.id(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      clock.instant(),
                      clock.instant()));
          return null;
        });
  }

  private Long closeParentTurn(ThreadState parent, Long openTurnStartId, Long turnEndId) {
    store.transaction(
        tx -> {
          ThreadState locked = tx.threads().lock(parent.id()).orElseThrow();
          EntryPath path = tx.entries().loadPath(locked.headEntryId());
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      path.root().sessionId(),
                      locked.headEntryId(),
                      new TurnEndPayload(openTurnStartId, TurnEndOutcome.COMPLETED, false, null),
                      clock.instant()));
          tx.threads().update(locked.advanceHead(turnEndId, clock.instant()));
          return null;
        });
    return turnEndId;
  }

  private void insertChildMaterializedTool(
      ThreadState parent,
      Long parentHeadId,
      Long childThreadId,
      Long toolInvocationId,
      UUID submissionId,
      BranchSettings settings,
      AssistantMessageMetadata assistantMetadata) {
    Long turnStartId = store.nextId();
    Long userEntryId = store.nextId();
    Long assistantEntryId = store.nextId();
    Long resultEntryId = store.nextId();
    TurnIdentity identity =
        TurnControlCommands.identity(turnStartId, childThreadId, parentHeadId, settings);
    MessagePayload resultPayload =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call-child",
                        "bash",
                        "bash",
                        List.of(new TextMessageContent("ok")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                toolInvocationId,
                assistantEntryId,
                0,
                ToolResultStatus.SUCCEEDED,
                null,
                new ToolInputReceipt(submissionId, identity.actorId(), T5)));
    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStartId,
                      parent.sessionId(),
                      parentHeadId,
                      TurnStartPayload.execution(
                          TurnStartReason.INPUT, settings, childThreadId, identity),
                      clock.instant()));
          tx.entries()
              .insert(
                  new Entry(
                      userEntryId,
                      parent.sessionId(),
                      turnStartId,
                      new MessagePayload(AgentMessage.user("child input"), null, null),
                      clock.instant()));
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      parent.sessionId(),
                      userEntryId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new ToolCallMessageContent("call-child", "bash", "bash", "{}"))),
                          assistantMetadata,
                          null),
                      clock.instant()));
          tx.entries()
              .insert(
                  new Entry(
                      resultEntryId,
                      parent.sessionId(),
                      assistantEntryId,
                      resultPayload,
                      clock.instant()));
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      parent.sessionId(),
                      parent.rootThreadId(),
                      resultEntryId,
                      null,
                      "child-" + childThreadId,
                      parent.id(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      clock.instant(),
                      clock.instant()));
          return null;
        });
  }

  private TurnToolInputSubmissionCommand ownTurnSubmission(
      Long childId, Long toolId, UUID submissionId) {
    TurnIdentity identity = TurnControlCommands.identity(runtime, childId);
    return new TurnToolInputSubmissionCommand(
        childId, identity.actorId(), identity.controlId(), toolId, submissionId, false, List.of());
  }

  /**
   * 子 Thread 等待人工输入：接受回答只推进该子 Thread（version +1、登记自己的 THREAD Work、等待投影消失）， 父线程的运行状态与 durable
   * 事实不被接受路径改写——父线程既不推进也不登记 Work，绝不被误判为可交付。
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void childThreadAskUserAcceptancePreservesParentState(boolean notifyParent) {
    Long parentId = seedIdleParent(store);
    ToolBaseline child =
        seedAskUserBaseline(
            store, parentId, ThreadExecutionControl.RUNNABLE, ASK_USER_QUESTIONNAIRE);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(child.threadId()).orElseThrow();
          tx.threads().update(thread.reserveCommandSequences(1, T2));
          var payload = HarnessRuntimeTestSupport.userMessagePayload("delegated-task");
          var source =
              new ThreadCommand(
                  child.threadId(),
                  1L,
                  payload,
                  TestIds.key(40),
                  ThreadCommandPayloadJsonCodec.requestHash(payload),
                  null,
                  null,
                  null,
                  T2);
          tx.commands().insert(List.of(source));
          tx.commands().update(List.of(source.markApplied(child.turnStartEntryId())));
          if (notifyParent) {
            tx.joins()
                .insert(
                    new ThreadJoin(
                        tx.nextId(),
                        parentId,
                        child.threadId(),
                        1L,
                        null,
                        null,
                        null,
                        T2,
                        T2,
                        JoinDelivery.NOTIFY_PARENT,
                        "Agent task",
                        null));
          }
          return null;
        });
    parkForInput(store, child, T3);
    long childVersion = threadVersion(child.threadId());
    ThreadRuntimeStatus expected =
        notifyParent ? ThreadRuntimeStatus.WAITING : ThreadRuntimeStatus.IDLE;
    assertEquals(expected, runtime.getThreadTree(parentId).getFirst().status());
    PendingInteraction pending = pendingInteraction(child.toolId());
    assertEquals(child.threadId(), pending.threadId());
    assertEquals(child.sessionId(), pending.sessionId());
    assertEquals("ask_user", pending.toolName());
    assertEquals(ToolInvocationStatus.WAITING_INPUT, pending.status());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadStatus(parentId));
    assertTrue(threadWork(parentId).isEmpty());
    long parentVersion = threadVersion(parentId);

    ToolInputAcceptance accepted =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime,
                command(
                    child.threadId(),
                    child.toolId(),
                    TestIds.key(31),
                    List.of(List.of("fast"), List.of("a")))));

    assertFalse(accepted.materialized());
    assertEquals(child.threadId(), accepted.threadId());
    assertEquals(key(31), accepted.receipt().submissionId());
    // 子线程只推进一次且仍为 ACTIVE（结果物化 Work 尚未执行），THREAD Work 指向子线程自己。
    assertEquals(childVersion + 1, threadVersion(child.threadId()));
    assertEquals(ThreadExecutionControl.RUNNABLE, threadStatus(child.threadId()));
    assertEquals(1L, threadWork(child.threadId()).orElseThrow().wakeVersion());
    assertEquals(expected, runtime.getThreadTree(parentId).getFirst().status());
    assertEquals(parentVersion, threadVersion(parentId));
    assertEquals(ThreadExecutionControl.RUNNABLE, threadStatus(parentId));
    assertTrue(threadWork(parentId).isEmpty());
    // 回答已 durable：该调用不再出现在待处理投影里。
    assertTrue(
        runtime.listPendingInteractions(null, null, 10).interactions().stream()
            .noneMatch(interaction -> interaction.invocationId().equals(child.toolId())));
  }

  /**
   * 已以 history cut 关闭的上一 turn 遗留的 WAITING_INPUT 调用：它仍属于同一 Thread 且仍在等待，但不在当前 TOOL_ACTIVE siblings
   * 内，因此不是可回答目标——回答必须落在当前 head 的真实调用上。
   */
  @Test
  void waitingInvocationOutsideTheCurrentToolContextIsNotAnswerable() {
    ToolBaseline stale = seedAskUserBaseline(store);
    parkForInput(store, stale, T3);
    Long liveToolId = seedClosedTurnWithLiveAskUser(stale);
    long versionBefore = threadVersion(stale.threadId());

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            stale.threadId(),
                            stale.toolId(),
                            TestIds.key(32),
                            List.of(List.of("fast"), List.of("a"))))));

    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, conflict);
    // 拒绝不触碰任何 durable 事实：陈旧等待保持 WAITING_INPUT，当前调用保持 READY，Thread 不推进。
    assertEquals(
        ToolInvocationStatus.WAITING_INPUT,
        store.transaction(tx -> tx.tools().find(stale.toolId()).orElseThrow()).status());
    assertEquals(
        ToolInvocationStatus.READY,
        store.transaction(tx -> tx.tools().find(liveToolId).orElseThrow()).status());
    assertEquals(versionBefore, threadVersion(stale.threadId()));
  }

  /**
   * 物化结果只能由原 Thread 精确 replay：同一 Session 的兄弟 Thread 不能凭 invocationId 冒充结果归属， 一律不适用且不推进自身，真实归属的精确
   * replay 仍照常成立。
   */
  @Test
  void materializedResultOwnedByAnotherThreadIsNotReplayable() {
    ToolBaseline baseline = seedAskUserBaseline(store);
    parkForInput(store, baseline, T3);
    var identity = TurnControlCommands.identity(runtime, baseline.threadId());
    UUID submissionId = key(33);
    List<List<String>> answers = List.of(List.of("fast"), List.of("a"));
    runtime.submitTurnToolInput(
        TurnControlCommands.submission(
            runtime, command(baseline.threadId(), baseline.toolId(), submissionId, answers)));
    materializeTerminalTool(baseline.threadId(), baseline.toolId(), TestIds.id(60));
    Long siblingThreadId = seedThreadAt(store, baseline.rootEntryId());
    long siblingVersion = threadVersion(siblingThreadId);

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        identity,
                        command(siblingThreadId, baseline.toolId(), submissionId, answers))));

    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, conflict);
    assertEquals(siblingVersion, threadVersion(siblingThreadId));
    ToolInputAcceptance replayed =
        runtime.submitTurnToolInput(
            TurnControlCommands.submission(
                runtime, command(baseline.threadId(), baseline.toolId(), submissionId, answers)));
    assertTrue(replayed.materialized());
    assertEquals(submissionId, replayed.receipt().submissionId());
  }

  /** 物化后的执行型工具结果（无人工回执）不是问答目标：即使调用行已按清理语义消失，也不得把执行结果当成已接受回答， 且拒绝不产生任何新事实。 */
  @Test
  void materializedExecutedToolResultWithoutReceiptIsNotAnInputTarget() {
    ToolBaseline baseline = seedToolBaseline(store);
    approveTool(store, baseline.toolId());
    markRunningTool(store, baseline.toolId());
    succeedTool(store, baseline.toolId());
    materializeTerminalTool(baseline.threadId(), baseline.toolId(), TestIds.id(61));
    long versionBefore = threadVersion(baseline.threadId());

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(),
                            baseline.toolId(),
                            TestIds.key(34),
                            List.of(List.of("fast"))))));

    assertConflict(HarnessConflictReason.INPUT_SUBMISSION_NOT_APPLICABLE, conflict);
    assertEquals(versionBefore, threadVersion(baseline.threadId()));
  }

  /**
   * 冻结问卷损坏（ask_user 参数无法解码为问卷）时 fail closed：提交以运行时错误终止且不写入任何 durable 事实， 绝不猜测或降级问卷，等待事实与 Work
   * 保持提交前的形状。
   */
  @Test
  void brokenFrozenQuestionnaireFailsClosedWithoutGuessingAnswers() {
    ToolBaseline baseline =
        seedAskUserBaseline(
            store, null, ThreadExecutionControl.RUNNABLE, QUESTIONNAIRE_WITHOUT_QUESTIONS);
    ToolInvocation waiting = parkForInput(store, baseline, T3);
    long versionBefore = threadVersion(baseline.threadId());

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                runtime.submitTurnToolInput(
                    TurnControlCommands.submission(
                        runtime,
                        command(
                            baseline.threadId(),
                            baseline.toolId(),
                            TestIds.key(35),
                            List.of(List.of("fast"))))));

    assertTrue(failure.getMessage().contains("frozen questionnaire"));
    assertEquals(
        waiting, store.transaction(tx -> tx.tools().find(baseline.toolId()).orElseThrow()));
    assertEquals(versionBefore, threadVersion(baseline.threadId()));
    assertTrue(threadWork(baseline.threadId()).isEmpty());
  }

  private ThreadExecutionControl threadStatus(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow()).executionControl();
  }

  private long threadVersion(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow()).version();
  }

  private Optional<Work> threadWork(Long threadId) {
    return store.transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, threadId)));
  }

  private PendingInteraction pendingInteraction(Long invocationId) {
    return runtime.listPendingInteractions(null, null, 10).interactions().stream()
        .filter(interaction -> interaction.invocationId().equals(invocationId))
        .findFirst()
        .orElseThrow();
  }

  /** 按生产 mapper 物化 terminal 调用：追加 TOOL 结果 Entry、推进 head，并物理删除调用行。 */
  private void materializeTerminalTool(Long threadId, Long toolId, Long entryId) {
    ToolInvocation terminal = store.transaction(tx -> tx.tools().find(toolId).orElseThrow());
    MessagePayload payload =
        new HistoryPayloadMapper().toolResultPayload(terminal, ImageInputTier.P1080);
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          EntryPath path = tx.entries().loadPath(thread.headEntryId());
          Instant now = clock.instant();
          tx.entries()
              .insert(
                  new Entry(entryId, path.root().sessionId(), thread.headEntryId(), payload, now));
          tx.threads().update(thread.advanceHead(entryId, now));
          tx.tools().lockByAssistantEntry(terminal.assistantEntryId());
          tx.tools().deleteByIds(List.of(toolId));
          return null;
        });
  }

  /**
   * 以 history cut 关闭当前 turn（保留陈旧 WAITING_INPUT 调用行）后开启新 turn，并在新 turn 的 ASSISTANT head 上 挂一个 READY
   * 的 ask_user sibling；返回该当前调用的 ID。
   */
  private Long seedClosedTurnWithLiveAskUser(ToolBaseline stale) {
    return store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(stale.threadId()).orElseThrow();
          Long turnEndId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      stale.sessionId(),
                      stale.assistantEntryId(),
                      new TurnEndPayload(
                          stale.turnStartEntryId(),
                          TurnEndOutcome.CANCELLED,
                          false,
                          TurnEndReason.HISTORY_CUT),
                      T3));
          ThreadState closed = thread.advanceHead(turnEndId, T3);
          tx.threads().update(closed);
          Long turnStartId = tx.nextId();
          tx.entries()
              .insert(
                  turnStartEntry(turnStartId, stale.sessionId(), turnEndId, T3, stale.threadId()));
          ThreadState opened = closed.advanceHead(turnStartId, T3);
          tx.threads().update(opened);
          Long userEntryId = tx.nextId();
          tx.entries().insert(userMessageEntry(userEntryId, stale.sessionId(), turnStartId, T3));
          ModelRequestSpec requestSpec = askUserModelRequest();
          ProviderResponse response =
              responseWithToolCall("call-2", "ask_user", ASK_USER_QUESTIONNAIRE);
          Long assistantEntryId = tx.nextId();
          tx.entries()
              .insert(
                  mappedAssistantEntry(
                      assistantEntryId,
                      stale.sessionId(),
                      userEntryId,
                      T3,
                      requestSpec,
                      response,
                      T3));
          Long modelId = tx.nextId();
          ModelInvocation model =
              modelInvocationWithRequest(
                  modelId, stale.threadId(), turnStartId, turnStartId, requestSpec, T3);
          builtin(store, tx).insertModelInvocation(model);
          builtin(store, tx).updateModelInvocation(model.markRunning(T3));
          ModelInvocation succeeded = model.markRunning(T3).succeed(response, null, T3);
          builtin(store, tx).updateModelInvocation(succeeded);
          builtin(store, tx)
              .updateModelInvocation(succeeded.attachResultEntry(assistantEntryId, T3));
          Long liveToolId = tx.nextId();
          tx.tools()
              .insert(
                  List.of(
                      new ToolInvocation(
                          liveToolId,
                          stale.threadId(),
                          turnStartId,
                          assistantEntryId,
                          0,
                          new ToolCall("call-2", "ask_user", ASK_USER_QUESTIONNAIRE),
                          tx.tools().find(stale.toolId()).orElseThrow().binding(),
                          ToolInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          T3,
                          T3,
                          null)));
          tx.threads().update(opened.advanceHead(assistantEntryId, T3));
          return liveToolId;
        });
  }

  private ToolInputAcceptance submitAfter(
      CountDownLatch start, TurnToolInputSubmissionCommand command) {
    try {
      if (!start.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for concurrent start");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
    return runtime.submitTurnToolInput(TurnControlCommands.submission(runtime, command));
  }
}
