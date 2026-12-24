package fun.fengwk.kkstudio.harness.runtime.thread;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@link ThreadInputDemand} 抽取自 Processor 的同一输入需求判据，本测试以 typed 矩阵锁定其语义：消息/通知构成 turn 需求，
 * 设置与已终结命令不构成。已物化但未越过输入水位的 APPLIED 通知由 store 原语判定，其状态矩阵在 {@code HarnessStoreCommandContract} 中对两种
 * store 一起验证。
 */
class ThreadInputDemandTest {

  private static final Instant T0 = Instant.ofEpochMilli(1_000);

  /** 纯类型判据：USER / CUSTOM / NOTIFICATION 构成需求，SET_* 与空集不构成。 */
  @Test
  void hasQueuedDemandDependsOnlyOnTurnDrivingTypes() {
    assertTrue(ThreadInputDemand.hasQueuedDemand(List.of(command(1L, userMessage(), null, null))));
    assertTrue(
        ThreadInputDemand.hasQueuedDemand(List.of(command(1L, customMessage(), null, null))));
    assertTrue(
        ThreadInputDemand.hasQueuedDemand(
            List.of(command(1L, notification(UUID.randomUUID()), null, null))));
    assertFalse(
        ThreadInputDemand.hasQueuedDemand(
            List.of(
                command(
                    1L,
                    new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}")),
                    null,
                    null))));
    assertFalse(ThreadInputDemand.hasQueuedDemand(List.of()));
  }

  /** queued 用户消息构成输入需求。 */
  @Test
  void hasInputDemandTrueForQueuedUserMessage() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    insertCommands(store, baseline, command(1L, userMessage(), null, null));
    assertTrue(hasInputDemand(store, baseline.threadId()));
  }

  /** queued 设置命令不构成输入需求。 */
  @Test
  void hasInputDemandFalseForQueuedSettingOnly() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    insertCommands(
        store,
        baseline,
        command(
            1L, new SetExecutionCommandPayload(new ExecutionSelection("fake", "{}")), null, null));
    assertFalse(hasInputDemand(store, baseline.threadId()));
  }

  /** 无任何命令时没有输入需求。 */
  @Test
  void hasInputDemandFalseWhenNoCommands() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    assertFalse(hasInputDemand(store, baseline.threadId()));
  }

  private static void insertCommands(
      InMemoryHarnessStore store,
      HarnessRuntimeTestSupport.Baseline baseline,
      ThreadCommand command) {
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(
                          baseline.threadId(), command.sequence(), command.payload(), null, null)));
          return null;
        });
  }

  private static boolean hasInputDemand(InMemoryHarnessStore store, UUID threadId) {
    return store.<Boolean>transaction(
        tx -> {
          tx.threads().lock(threadId);
          return ThreadInputDemand.hasInputDemand(tx, tx.threads().find(threadId).orElseThrow());
        });
  }

  private static ThreadCommandPayload userMessage() {
    return new UserMessageCommandPayload(AgentMessage.user("hello"));
  }

  private static ThreadCommandPayload customMessage() {
    return new CustomMessageCommandPayload(AgentMessage.user("custom"));
  }

  private static ThreadCommandPayload notification(UUID notificationId) {
    return new NotificationCommandPayload(
        new NotificationPayload(
            notificationId,
            NotificationKind.JOB_RESULT,
            TestIds.id(9),
            new JobReceipt(
                "job", JobKind.SUBAGENT, JobStatus.COMPLETED, "agent", null, null, null, null),
            null));
  }

  private static ThreadCommand command(
      long sequence, ThreadCommandPayload payload, UUID appliedEntryId, UUID stopRequestId) {
    return command(TestIds.id(1), sequence, payload, appliedEntryId, stopRequestId);
  }

  private static ThreadCommand command(
      UUID threadId,
      long sequence,
      ThreadCommandPayload payload,
      UUID appliedEntryId,
      UUID stopRequestId) {
    return new ThreadCommand(
        threadId,
        sequence,
        payload,
        TestIds.id(100 + sequence),
        ThreadCommandPayloadJsonCodec.requestHash(payload),
        appliedEntryId,
        stopRequestId,
        stopRequestId == null ? null : T0,
        T0);
  }
}
