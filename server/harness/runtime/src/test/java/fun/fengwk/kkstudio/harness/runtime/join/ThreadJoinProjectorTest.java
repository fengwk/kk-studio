package fun.fengwk.kkstudio.harness.runtime.join;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TaskBudget;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ThreadJoinProjector} 的只读凭据投影与切片语义测试。
 *
 * <p>测试意图：
 *
 * <ol>
 *   <li>未匹配的 ThreadJoin 返回 empty；
 *   <li>已匹配的 ThreadJoin 严格以其冻结的 terminalEntryId 为 head 加载路径；
 *   <li>执行切片从源命令的 appliedEntryId 起算，不取切片之前的助手输出；
 *   <li>执行前被取消（未产生 turnStart 或已被取消）结算为 CANCELLED 且 partial/report 为空；
 *   <li>COMPLETED、FAILED、STOPPED、CANCELLED 四种终态的 report/partial/error 映射与契约完全一致；
 *   <li>多轮次/多命令时，后续轮次的推进不影响先前 Join 的固定凭据（fixed head snapshot）。
 * </ol>
 */
class ThreadJoinProjectorTest {

  private static final String VALID_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final BranchSettings SETTINGS =
      new BranchSettings(TestIds.id(901L), new ExecutionSelection("fake", "{}"));
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-01-01T00:00:01Z");
  private static final Instant T2 = Instant.parse("2026-01-01T00:00:02Z");

  private InMemoryHarnessStore store;
  private Long sessionId;
  private Long childThreadId;
  private Long rootEntryId;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    sessionId = id(1);
    childThreadId = id(2);
    rootEntryId = id(3);

    store.transaction(
        tx -> {
          tx.sessions().insert(new Session(sessionId, "test-session", T0));
          tx.entries()
              .insert(new Entry(rootEntryId, sessionId, null, new RootPayload(SETTINGS), T0));
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      sessionId,
                      null,
                      rootEntryId,
                      VALID_HASH,
                      "test-thread",
                      childThreadId,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
  }

  @Test
  void unmatchedJoinReturnsEmpty() {
    // 测试意图：验证尚未匹配（terminalEntryId 为 null）的 join 投影返回 empty。
    ThreadJoin join =
        new ThreadJoin(
            id(10),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            null,
            null,
            null,
            T0,
            T0,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> receipt = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertFalse(receipt.isPresent());
          return null;
        });
  }

  @Test
  void missingSourceCommandThrowsIllegalStateException() {
    // 测试意图：验证如果数据库中缺失 join 所引用的 sourceCommandSequence，抛出 IllegalStateException。
    ThreadJoin join =
        new ThreadJoin(
            id(10),
            id(11),
            childThreadId,
            99L,
            10,
            0L,
            rootEntryId,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          assertThrows(
              IllegalStateException.class, () -> ThreadJoinProjector.INSTANCE.project(tx, join));
          return null;
        });
  }

  @Test
  void cancelledBeforeExecutionProducesCancelledOutcomeWithoutOlderAssistant() {
    // 测试意图：验证在执行前被取消的命令投影为 CANCELLED 终态，且绝不误取更早轮次的历史助手回复。
    Long turnStart1 = id(100);
    Long user1 = id(101);
    Long assistant1 = id(102);
    Long turnEnd1 = id(103);

    store.transaction(
        tx -> {
          // 第 1 轮正常完成
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user1, sessionId, turnStart1, "first prompt", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistant1, sessionId, user1, assistantPayload("older assistant reply"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          // 命令 1（已应用）与 命令 2（执行前已取消）
          seedAppliedCommand(tx, childThreadId, 1L, "first prompt", turnStart1);
          seedCancelledCommand(tx, childThreadId, 2L, "second prompt", key(999));
          return null;
        });

    ThreadJoin join2 =
        new ThreadJoin(
            id(20),
            id(11),
            childThreadId,
            2L,
            10,
            0L,
            turnEnd1,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join2);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(id(20), receipt.invocationId());
          assertEquals(childThreadId, receipt.childThreadId());
          assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
          assertNull(receipt.report());
          assertNull(receipt.partialResult());
          assertEquals("Cancelled before execution.", receipt.error());
          return null;
        });
  }

  @Test
  void unappliedSourceCommandNotCancelledThrowsIllegalStateException() {
    // 测试意图：验证当已匹配的 Join 所引用的源命令仍未应用 TURN_START 且未被取消时，属于不变量破损，抛出 IllegalStateException。
    store.transaction(
        tx -> {
          seedQueuedCommand(tx, childThreadId, 1L, "unapplied prompt");
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(30),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            rootEntryId,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          assertThrows(
              IllegalStateException.class, () -> ThreadJoinProjector.INSTANCE.project(tx, join));
          return null;
        });
  }

  @Test
  void appliedTurnStartMissingFromHeadPathThrowsIllegalStateException() {
    // 测试意图：验证当 appliedEntryId 不在 terminalEntryId 路径上时判定为不变量破损，抛出
    // IllegalStateException（不伪造 CANCELLED）。
    Long turnStartOrphan = id(200);
    Long userOrphan = id(201);
    Long assistantOrphan = id(202);
    Long turnEndOrphan = id(203);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStartOrphan,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(userOrphan, sessionId, turnStartOrphan, "task prompt", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistantOrphan,
                      sessionId,
                      userOrphan,
                      assistantPayload("orphan reply"),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEndOrphan,
                      sessionId,
                      assistantOrphan,
                      new TurnEndPayload(turnStartOrphan, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "task prompt", turnStartOrphan);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(31),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            rootEntryId,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          assertThrows(
              IllegalStateException.class, () -> ThreadJoinProjector.INSTANCE.project(tx, join));
          return null;
        });
  }

  @Test
  void completedTurnProducesCompletedOutcomeWithLastReport() {
    // 测试意图：验证正常 COMPLETED 的 Turn 提取切片内最后一段助手文本作为 report，partialResult 与 error 为 null。
    Long turnStart1 = id(300);
    Long user = id(301);
    Long draftAssistant = id(302);
    Long turnEnd1 = id(303);
    Long turnStartContinuation = id(304);
    Long finalAssistant = id(305);
    Long turnEnd2 = id(306);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart1, "implement feature", T0));
          tx.entries()
              .insert(
                  new Entry(draftAssistant, sessionId, user, assistantPayload("first draft"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      draftAssistant,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, true, null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnStartContinuation,
                      sessionId,
                      turnEnd1,
                      new TurnStartPayload(TurnStartReason.CONTINUATION, SETTINGS, childThreadId),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      finalAssistant,
                      sessionId,
                      turnStartContinuation,
                      assistantPayload("final solution"),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd2,
                      sessionId,
                      finalAssistant,
                      new TurnEndPayload(
                          turnStartContinuation, TurnEndOutcome.COMPLETED, false, null),
                      T1));

          seedAppliedCommand(tx, childThreadId, 1L, "implement feature", turnStart1);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(40),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd2,
            finalAssistant,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
          assertEquals("final solution", receipt.report());
          assertNull(receipt.partialResult());
          assertNull(receipt.error());

          String xml =
              NotificationText.render(
                  new JobReceipt(
                      join.invocationId().toString(),
                      JobKind.SUBAGENT,
                      JobStatus.COMPLETED,
                      join.title(),
                      join.toolCallId(),
                      receipt.childThreadId(),
                      receipt.report(),
                      receipt.error(),
                      null,
                      JobSource.KK));
          assertTrue(xml.contains("status=\"COMPLETED\""), xml);
          assertTrue(xml.contains("<result>\nfinal solution\n</result>"), xml);
          return null;
        });
  }

  /** 测试意图：COMPLETED 但 join 未冻结 finalAnswerEntryId 时 report 必须为 null，不借用切片内更早的助手文本。 */
  @Test
  void completedWithoutFrozenFinalAnswerDoesNotBorrowEarlierAssistantText() {
    Long turnStart = id(320);
    Long user = id(321);
    Long draftAssistant = id(322);
    Long turnEnd = id(323);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "do work", T0));
          tx.entries()
              .insert(
                  new Entry(
                      draftAssistant, sessionId, user, assistantPayload("old draft answer"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      draftAssistant,
                      new TurnEndPayload(turnStart, TurnEndOutcome.COMPLETED, false, null),
                      T0));
          seedAppliedCommand(tx, childThreadId, 1L, "do work", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(42),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T0,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          ThreadJoinReceipt receipt = ThreadJoinProjector.INSTANCE.project(tx, join).orElseThrow();
          assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
          assertNull(receipt.report());
          assertNull(receipt.partialResult());
          assertNull(receipt.error());
          // 绝不泄露切片内更早的助手文本。
          assertNull(receipt.report() == null ? null : receipt.report());
          return null;
        });
  }

  @Test
  void failedTurnWithAssistantTextAndErrorPayloadSeparatesPartialResultAndError() {
    // 测试意图：验证 FAILED 终态保留 partial assistant 文本作为 partialResult，且 error 携带 AssistantErrorPayload
    // 中的错误信息（助手文本不被 AssistantErrorEntry 覆盖）。
    Long turnStart1 = id(400);
    Long user1 = id(401);
    Long assistant1 = id(402);
    Long turnEnd1 = id(403);
    Long turnStart2 = id(404);
    Long assistantError = id(405);
    Long turnEnd2 = id(406);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user1, sessionId, turnStart1, "run task", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistant1,
                      sessionId,
                      user1,
                      assistantPayload("partial draft solution"),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, true, null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnStart2,
                      sessionId,
                      turnEnd1,
                      new TurnStartPayload(TurnStartReason.CONTINUATION, SETTINGS, childThreadId),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantError,
                      sessionId,
                      turnStart2,
                      new AssistantErrorPayload(
                          new AssistantError("TURN_FAILED", "rate limit exceeded"), null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd2,
                      sessionId,
                      assistantError,
                      new TurnEndPayload(
                          turnStart2, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED),
                      T1));

          seedAppliedCommand(tx, childThreadId, 1L, "run task", turnStart1);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(50),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd2,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.ERROR, receipt.outcome());
          assertNull(receipt.report());
          assertEquals("partial draft solution", receipt.partialResult());
          assertEquals("rate limit exceeded", receipt.error());
          return null;
        });
  }

  @Test
  void failedTurnWithErrorPayloadOnlyProducesNullPartialResultAndDurableError() {
    // 测试意图：验证在无助手文本产出的 FAILED 终态下，partialResult 为 null，error 正确承载 AssistantErrorPayload 中的错误信息。
    Long turnStart = id(410);
    Long user = id(411);
    Long assistantError = id(412);
    Long turnEnd = id(413);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "run task", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistantError,
                      sessionId,
                      user,
                      new AssistantErrorPayload(
                          new AssistantError("TURN_FAILED", "rate limit"), null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistantError,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "run task", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(51),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.ERROR, receipt.outcome());
          assertNull(receipt.report());
          assertNull(receipt.partialResult());
          assertEquals("rate limit", receipt.error());
          return null;
        });
  }

  @Test
  void longDurableErrorStaysCompleteInReceiptWhileRenderedPreviewIsBounded() {
    // 测试意图：持久化 AssistantError 正文在投影凭据中逐字完整（源错误不变），仅渲染出的模型可见 XML 被有界截断。
    String longError = "错".repeat(1_500);
    Long turnStart = id(490);
    Long user = id(491);
    Long assistantError = id(492);
    Long turnEnd = id(493);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "run task", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistantError,
                      sessionId,
                      user,
                      new AssistantErrorPayload(new AssistantError("TURN_FAILED", longError), null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistantError,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "run task", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(52),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          ThreadJoinReceipt receipt = ThreadJoinProjector.INSTANCE.project(tx, join).orElseThrow();
          assertEquals(ThreadJoinOutcome.ERROR, receipt.outcome());
          assertEquals(longError, receipt.error(), "durable/source error must stay complete");

          String xml =
              NotificationText.render(
                  new JobReceipt(
                      join.invocationId().toString(),
                      JobKind.SUBAGENT,
                      JobStatus.FAILED,
                      join.title(),
                      join.toolCallId(),
                      receipt.childThreadId(),
                      receipt.partialResult(),
                      receipt.error(),
                      null,
                      JobSource.KK));
          assertFalse(xml.contains(longError), "model-visible error must be bounded");
          assertTrue(xml.contains("错".repeat(988) + NotificationText.TRUNCATION_MARKER), xml);
          return null;
        });
  }

  @Test
  void failedTurnWithoutErrorPayloadFallsBackToSynthesizedReason() {
    // 测试意图：验证在缺少 AssistantErrorPayload 时，FAILED 终态的 error 回退至合成为 subagent turn failed: <reason>。
    Long turnStart = id(420);
    Long user = id(421);
    Long assistant = id(422);
    Long turnEnd = id(423);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "run task", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      sessionId,
                      user,
                      assistantPayload("partial progress", GenerationStopReason.LENGTH),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistant,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.FAILED, false, TurnEndReason.OUTPUT_TRUNCATED),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "run task", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(52),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.ERROR, receipt.outcome());
          assertNull(receipt.report());
          assertEquals("partial progress", receipt.partialResult());
          assertEquals("subagent turn failed: OUTPUT_TRUNCATED", receipt.error());
          return null;
        });
  }

  @Test
  void stoppedTurnProducesCancelledOutcomeWithPartialReport() {
    // 测试意图：验证 STOPPED 终态（USER_STOP）映射为 CANCELLED，保留 AssistantAbortedPayload 文本为 partialResult。
    Long turnStart = id(500);
    Long user = id(501);
    Long aborted = id(502);
    Long turnEnd = id(503);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "long task", T0));
          tx.entries()
              .insert(
                  new Entry(
                      aborted,
                      sessionId,
                      user,
                      new AssistantAbortedPayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new TextMessageContent("halfway done")))),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      aborted,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "long task", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(60),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
          assertNull(receipt.report());
          assertEquals("halfway done", receipt.partialResult());
          assertEquals("Cancelled by user.", receipt.error());
          return null;
        });
  }

  @Test
  void stoppedTurnWithErrorPayloadUsesDurableErrorMessage() {
    // 测试意图：验证带有 AssistantErrorPayload 的 STOPPED 终态优先使用持久化错误信息。
    Long turnStart1 = id(510);
    Long user1 = id(511);
    Long assistant1 = id(512);
    Long turnEnd1 = id(513);
    Long turnStart2 = id(514);
    Long assistantError = id(515);
    Long turnEnd2 = id(516);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user1, sessionId, turnStart1, "long task", T0));
          tx.entries()
              .insert(
                  new Entry(assistant1, sessionId, user1, assistantPayload("halfway done"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, true, null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnStart2,
                      sessionId,
                      turnEnd1,
                      new TurnStartPayload(TurnStartReason.CONTINUATION, SETTINGS, childThreadId),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantError,
                      sessionId,
                      turnStart2,
                      new AssistantErrorPayload(
                          new AssistantError("CANCELLED", "Stopped by admin."), null),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd2,
                      sessionId,
                      assistantError,
                      new TurnEndPayload(
                          turnStart2, TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP),
                      T1));

          seedAppliedCommand(tx, childThreadId, 1L, "long task", turnStart1);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(61),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd2,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
          assertNull(receipt.report());
          assertEquals("halfway done", receipt.partialResult());
          assertEquals("Stopped by admin.", receipt.error());
          return null;
        });
  }

  @Test
  void pureStopBoundaryStillResolvesWhenNotificationsAndSettingsFollowOnThreadHead() {
    Long turnStart = id(1800);
    Long user = id(1801);
    Long assistant = id(1802);
    Long cutEnd = id(1803);
    Long stopBoundary = id(1804);
    Long trailingNotification = id(1805);
    Long trailingSettings = id(1806);

    store.transaction(
        tx -> {
          var childThread = tx.threads().lock(childThreadId).orElseThrow();
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "task stop", T0));
          tx.entries()
              .insert(
                  new Entry(assistant, sessionId, user, assistantPayload("work before stop"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      cutEnd,
                      sessionId,
                      assistant,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      stopBoundary,
                      sessionId,
                      cutEnd,
                      new StopPayload(TurnEndReason.USER_STOP, childThreadId),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      trailingNotification,
                      sessionId,
                      stopBoundary,
                      new NotificationPayload(
                          key(1807),
                          NotificationKind.TASK_BUDGET,
                          childThreadId,
                          null,
                          new TaskBudget(1, 5)),
                      T1));
          tx.entries()
              .insert(
                  new Entry(
                      trailingSettings,
                      sessionId,
                      trailingNotification,
                      new SettingsPayload(SETTINGS, childThreadId),
                      T1));
          tx.threads().update(childThread.advanceHead(trailingSettings, T1));
          seedAppliedCommand(tx, childThreadId, 1L, "task stop", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(61),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            stopBoundary,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          ThreadJoinReceipt receipt = ThreadJoinProjector.INSTANCE.project(tx, join).orElseThrow();
          assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
          assertEquals("work before stop", receipt.partialResult());
          assertEquals("Cancelled by user.", receipt.error());
          return null;
        });
  }

  @Test
  void cancelledTurnProducesCancelledOutcomeWithPartialReport() {
    // 测试意图：验证 CANCELLED 终态映射为 CANCELLED，错误信息为 Cancelled before completion.。
    Long turnStart = id(600);
    Long user = id(601);
    Long assistant = id(602);
    Long turnEnd = id(603);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "task x", T0));
          tx.entries()
              .insert(new Entry(assistant, sessionId, user, assistantPayload("some progress"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistant,
                      new TurnEndPayload(
                          turnStart, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "task x", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(70),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            null,
            null,
            T0,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();

          assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
          assertNull(receipt.report());
          assertEquals("some progress", receipt.partialResult());
          assertEquals("Cancelled before completion.", receipt.error());
          return null;
        });
  }

  @Test
  void sourceRangeSlicingIgnoresOlderTurns() {
    // 测试意图：验证同一子线程多轮执行时，第 2 轮 Join 仅切片第 2 轮条目，完全隔离第 1 轮助手回复。
    Long turnStart1 = id(700);
    Long user1 = id(701);
    Long assistant1 = id(702);
    Long turnEnd1 = id(703);

    Long turnStart2 = id(704);
    Long user2 = id(705);
    Long assistant2 = id(706);
    Long turnEnd2 = id(707);

    store.transaction(
        tx -> {
          // 轮次 1 (T0)
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user1, sessionId, turnStart1, "prompt 1", T0));
          tx.entries()
              .insert(
                  new Entry(assistant1, sessionId, user1, assistantPayload("reply turn 1"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          // 轮次 2 (T1)
          tx.entries()
              .insert(
                  new Entry(
                      turnStart2,
                      sessionId,
                      turnEnd1,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T1));
          tx.entries().insert(userEntry(user2, sessionId, turnStart2, "prompt 2", T1));
          tx.entries()
              .insert(
                  new Entry(assistant2, sessionId, user2, assistantPayload("reply turn 2"), T1));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd2,
                      sessionId,
                      assistant2,
                      new TurnEndPayload(turnStart2, TurnEndOutcome.COMPLETED, false, null),
                      T1));

          seedAppliedCommand(tx, childThreadId, 1L, "prompt 1", turnStart1);
          seedAppliedCommand(tx, childThreadId, 2L, "prompt 2", turnStart2);
          return null;
        });

    ThreadJoin join2 =
        new ThreadJoin(
            id(80),
            id(11),
            childThreadId,
            2L,
            10,
            0L,
            turnEnd2,
            assistant2,
            null,
            T1,
            T1,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join2);
          assertTrue(projected.isPresent());
          ThreadJoinReceipt receipt = projected.get();
          assertEquals("reply turn 2", receipt.report());
          assertFalse(receipt.report().contains("turn 1"));
          return null;
        });
  }

  @Test
  void fixedHeadSnapshotIgnoresSubsequentTurns() {
    // 测试意图：验证 Join 冻结的 terminalEntryId 在子线程后续推进产生新轮次时保持固定，投影结果不受未来轮次影响。
    Long turnStart1 = id(800);
    Long user1 = id(801);
    Long assistant1 = id(802);
    Long turnEnd1 = id(803);

    Long turnStart2 = id(804);
    Long user2 = id(805);
    Long assistant2 = id(806);
    Long turnEnd2 = id(807);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart1,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user1, sessionId, turnStart1, "task 1", T0));
          tx.entries()
              .insert(
                  new Entry(assistant1, sessionId, user1, assistantPayload("first answer"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd1,
                      sessionId,
                      assistant1,
                      new TurnEndPayload(turnStart1, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          seedAppliedCommand(tx, childThreadId, 1L, "task 1", turnStart1);
          return null;
        });

    // Join 1 在 turnEnd1 冻结匹配
    ThreadJoin join1 =
        new ThreadJoin(
            id(90),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd1,
            assistant1,
            null,
            T0,
            T0,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    // 子线程后续继续执行了第 2 轮并推进了 head (T2)
    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart2,
                      sessionId,
                      turnEnd1,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T2));
          tx.entries().insert(userEntry(user2, sessionId, turnStart2, "task 2", T2));
          tx.entries()
              .insert(
                  new Entry(assistant2, sessionId, user2, assistantPayload("second answer"), T2));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd2,
                      sessionId,
                      assistant2,
                      new TurnEndPayload(turnStart2, TurnEndOutcome.COMPLETED, false, null),
                      T2));

          seedAppliedCommand(tx, childThreadId, 2L, "task 2", turnStart2);
          return null;
        });

    store.transaction(
        tx -> {
          Optional<ThreadJoinReceipt> projected = ThreadJoinProjector.INSTANCE.project(tx, join1);
          assertTrue(projected.isPresent());
          assertEquals("first answer", projected.get().report());
          return null;
        });
  }

  @Test
  void handlesMultiInputAndCustomCommandPayloads() {
    // 测试意图：验证 UserMessage、CustomMessage 与多段 contents（Text + Json）的结果投影。
    Long turnStart = id(900);
    Long user = id(901);
    Long assistant = id(902);
    Long turnEnd = id(903);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      sessionId,
                      turnStart,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.USER,
                              List.of(
                                  new TextMessageContent("multi text "),
                                  new JsonMessageContent("{\"input\":1}"))),
                          null,
                          null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      sessionId,
                      user,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new TextMessageContent("part A "),
                                  new JsonMessageContent("{\"key\":\"value\"}"))),
                          assistantMetadata(),
                          null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistant,
                      new TurnEndPayload(turnStart, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          // 包含多段内容的 USER 命令与 CUSTOM_MESSAGE 命令
          tx.threads().lock(childThreadId);
          ThreadCommand cmdUser =
              new ThreadCommand(
                  childThreadId,
                  1L,
                  new UserMessageCommandPayload(
                      new AgentMessage(
                          AgentMessageRole.USER,
                          List.of(
                              new TextMessageContent("multi text "),
                              new JsonMessageContent("{\"input\":1}")))),
                  key(910),
                  VALID_HASH,
                  null,
                  null,
                  null,
                  T0);
          ThreadCommand cmdCustom =
              new ThreadCommand(
                  childThreadId,
                  2L,
                  new CustomMessageCommandPayload(
                      new AgentMessage(
                          AgentMessageRole.USER,
                          List.of(new TextMessageContent("custom instruction")))),
                  key(911),
                  VALID_HASH,
                  null,
                  null,
                  null,
                  T0);
          tx.commands().insert(List.of(cmdUser, cmdCustom));
          tx.commands()
              .update(List.of(cmdUser.markApplied(turnStart), cmdCustom.markApplied(turnStart)));
          return null;
        });

    store.transaction(
        tx -> {
          ThreadJoin joinUser =
              new ThreadJoin(
                  id(91),
                  id(11),
                  childThreadId,
                  1L,
                  10,
                  0L,
                  turnEnd,
                  assistant,
                  null,
                  T0,
                  T0,
                  JoinDelivery.NOTIFY_PARENT,
                  "Agent task",
                  null);
          ThreadJoin joinCustom =
              new ThreadJoin(
                  id(92),
                  id(11),
                  childThreadId,
                  2L,
                  10,
                  0L,
                  turnEnd,
                  assistant,
                  null,
                  T0,
                  T0,
                  JoinDelivery.NOTIFY_PARENT,
                  "Agent task",
                  null);
          ThreadJoinReceipt receiptUser =
              ThreadJoinProjector.INSTANCE.project(tx, joinUser).orElseThrow();
          assertEquals("part A {\"key\":\"value\"}", receiptUser.report());

          ThreadJoinReceipt receiptCustom =
              ThreadJoinProjector.INSTANCE.project(tx, joinCustom).orElseThrow();
          assertEquals(receiptUser.report(), receiptCustom.report());
          assertEquals(joinCustom.invocationId(), receiptCustom.invocationId());

          return null;
        });
  }

  @Test
  void projectsTheFrozenReportIndependentlyOfCommandType() {
    // 已应用命令无正文，投影应只读取冻结的最终回答。
    Long turnStart = id(960);
    Long user = id(961);
    Long assistant = id(962);
    Long turnEnd = id(963);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "ignored", T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistant, sessionId, user, assistantPayload("report after agent set"), T0));
          tx.entries()
              .insert(
                  new Entry(
                      turnEnd,
                      sessionId,
                      assistant,
                      new TurnEndPayload(turnStart, TurnEndOutcome.COMPLETED, false, null),
                      T0));

          tx.threads().lock(childThreadId);
          ThreadCommand cmdAgent =
              new ThreadCommand(
                  childThreadId,
                  1L,
                  new CustomMessageCommandPayload(AgentMessage.user("custom command")),
                  key(965),
                  VALID_HASH,
                  null,
                  null,
                  null,
                  T0);
          tx.commands().insert(List.of(cmdAgent));
          tx.commands().update(List.of(cmdAgent.markApplied(turnStart)));
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(97),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            turnEnd,
            assistant,
            null,
            T0,
            T0,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          ThreadJoinReceipt receipt = ThreadJoinProjector.INSTANCE.project(tx, join).orElseThrow();
          assertEquals("report after agent set", receipt.report());
          assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
          return null;
        });
  }

  @Test
  void nonTurnEndHeadThrowsIllegalStateException() {
    // 测试意图：验证如果 terminalEntryId 指向非 TurnEndPayload 的条目，抛出 IllegalStateException。
    Long turnStart = id(950);
    Long user = id(951);
    Long assistant = id(952);

    store.transaction(
        tx -> {
          tx.entries()
              .insert(
                  new Entry(
                      turnStart,
                      sessionId,
                      rootEntryId,
                      new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, childThreadId),
                      T0));
          tx.entries().insert(userEntry(user, sessionId, turnStart, "task", T0));
          tx.entries()
              .insert(new Entry(assistant, sessionId, user, assistantPayload("hanging reply"), T0));
          seedAppliedCommand(tx, childThreadId, 1L, "task", turnStart);
          return null;
        });

    ThreadJoin join =
        new ThreadJoin(
            id(96),
            id(11),
            childThreadId,
            1L,
            10,
            0L,
            assistant,
            null,
            null,
            T0,
            T0,
            JoinDelivery.NOTIFY_PARENT,
            "Agent task",
            null);

    store.transaction(
        tx -> {
          assertThrows(
              IllegalStateException.class, () -> ThreadJoinProjector.INSTANCE.project(tx, join));
          return null;
        });
  }

  @Test
  void validatesNullArguments() {
    // 测试意图：验证 tx 与 join 的非空防御。
    assertThrows(
        NullPointerException.class,
        () ->
            ThreadJoinProjector.INSTANCE.project(null, initialJoin(id(1), id(11), childThreadId)));

    store.transaction(
        tx -> {
          assertThrows(
              NullPointerException.class, () -> ThreadJoinProjector.INSTANCE.project(tx, null));
          return null;
        });
  }

  private static Entry userEntry(
      Long id, Long sessionId, Long parentEntryId, String text, Instant createdAt) {
    return new Entry(
        id,
        sessionId,
        parentEntryId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))),
            null,
            null),
        createdAt);
  }

  private static void seedAppliedCommand(
      HarnessStore.Transaction tx, Long threadId, long sequence, String prompt, Long turnStartId) {
    tx.threads().lock(threadId);
    ThreadCommand queued =
        new ThreadCommand(
            threadId,
            sequence,
            new UserMessageCommandPayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(prompt)))),
            key(sequence * 100),
            VALID_HASH,
            null,
            null,
            null,
            T0);
    tx.commands().insert(List.of(queued));
    tx.commands().update(List.of(queued.markApplied(turnStartId)));
  }

  private static void seedQueuedCommand(
      HarnessStore.Transaction tx, Long threadId, long sequence, String prompt) {
    tx.threads().lock(threadId);
    ThreadCommand queued =
        new ThreadCommand(
            threadId,
            sequence,
            new UserMessageCommandPayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(prompt)))),
            key(sequence * 100),
            VALID_HASH,
            null,
            null,
            null,
            T0);
    tx.commands().insert(List.of(queued));
  }

  private static void seedCancelledCommand(
      HarnessStore.Transaction tx,
      Long threadId,
      long sequence,
      String prompt,
      UUID stopRequestId) {
    tx.threads().lock(threadId);
    ThreadCommand queued =
        new ThreadCommand(
            threadId,
            sequence,
            new UserMessageCommandPayload(
                new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(prompt)))),
            key(sequence * 100),
            VALID_HASH,
            null,
            null,
            null,
            T0);
    tx.commands().insert(List.of(queued));
    tx.commands().update(List.of(queued.cancel(stopRequestId, T0)));
  }

  private static AssistantMessageMetadata assistantMetadata() {
    return assistantMetadata(GenerationStopReason.COMPLETE);
  }

  private static AssistantMessageMetadata assistantMetadata(GenerationStopReason stopReason) {
    return new AssistantMessageMetadata(
        stopReason, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L));
  }

  private static MessagePayload assistantPayload(String text) {
    return assistantPayload(text, GenerationStopReason.COMPLETE);
  }

  private static MessagePayload assistantPayload(String text, GenerationStopReason stopReason) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))),
        assistantMetadata(stopReason),
        null);
  }

  private ThreadJoin initialJoin(Long invocationId, Long parentThreadId, Long childThreadId) {
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        1L,
        10,
        0L,
        null,
        null,
        null,
        T0,
        T0,
        JoinDelivery.NOTIFY_PARENT,
        "Agent task",
        null);
  }
}
