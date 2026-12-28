package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.NOW;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.path;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.seedCommand;
import static fun.fengwk.kkstudio.harness.runtime.processor.TurnPlanTestSupport.userMessage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionBranchContract;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@link TurnPlanBuilder} 的压缩相关分支：preparation 与 reason 必须成对、压缩回合不消费任何 Command、压缩分支首轮只消费内部指令。
 *
 * <p>与 {@link TurnPlanTest} 互补：这里只覆盖 TurnPlan 快照之外的 planner 决策，不重复其命令物化与快照校验断言。
 */
class TurnPlanBuilderCompactionTest {

  /** 测试意图：压缩分支续轮不消费排队用户输入，且不携带压缩协调 preparation。 */
  @Test
  void compactionBranchContinuationConsumesNoQueuedCommands() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath base = path(store, baseline.threadId());
    List<Entry> entries = new ArrayList<>(base.entries());
    UUID sessionId = base.root().sessionId();
    UUID branchStartId = TestIds.id(7770);
    entries.add(
        new Entry(
            branchStartId,
            sessionId,
            entries.getLast().id(),
            new TurnStartPayload(
                TurnStartReason.COMPACTION_BRANCH_INPUT,
                base.baseSettings(),
                baseline.threadId(),
                null),
            NOW));
    entries.add(
        new Entry(
            TestIds.id(7771),
            sessionId,
            branchStartId,
            new CustomMessagePayload(
                AgentMessage.user(CompactionBranchContract.INSTRUCTION_PREFIX + "summarize")),
            NOW));
    entries.add(
        new Entry(
            TestIds.id(7773),
            sessionId,
            TestIds.id(7771),
            new TurnEndPayload(
                branchStartId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
            NOW));
    EntryPath sourcePath = new EntryPath(entries);
    ThreadCommand queuedUser =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store, baseline.threadId(), new UserMessageCommandPayload(userMessage("later"))));

    TurnPlan plan =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                sourcePath,
                TurnStartReason.COMPACTION_BRANCH_CONTINUATION,
                List.of(queuedUser),
                2L,
                ids(8_000L),
                NOW,
                false,
                List.of(),
                null);

    assertEquals(List.of(), plan.consumedCommands());
    assertEquals(TurnStartReason.COMPACTION_BRANCH_CONTINUATION, plan.reason());
  }

  /** 测试意图：压缩分支首轮只消费固定内部指令，不消费同一批次排队的用户消息。 */
  @Test
  void compactionBranchInputConsumesOnlyTheInternalInstruction() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    EntryPath sourcePath = path(store, baseline.threadId());
    AgentMessage instruction =
        AgentMessage.user(CompactionBranchContract.INSTRUCTION_PREFIX + "summarize the history");
    ThreadCommand custom =
        command(
            store,
            baseline.threadId(),
            seedCommand(store, baseline.threadId(), new CustomMessageCommandPayload(instruction)));
    ThreadCommand queuedUser =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store, baseline.threadId(), new UserMessageCommandPayload(userMessage("later"))));

    TurnPlan plan =
        build(
            baseline.threadId(),
            sourcePath,
            TurnStartReason.COMPACTION_BRANCH_INPUT,
            List.of(custom, queuedUser));

    assertEquals(List.of(custom), plan.consumedCommands());
    assertEquals(List.of(custom, queuedUser), plan.plannedCommands());
    assertEquals(2, plan.candidateEntries().size());
    CustomMessagePayload frozen = (CustomMessagePayload) plan.candidateEntries().get(1).payload();
    assertEquals(instruction, frozen.message());
  }

  @Test
  void preparationTravelsOnlyWithUserMessageAndNeverOnContinuationOrNotificationInput() {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("fake", "{}"));
    ThreadCommand user =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new UserMessageCommandPayload(
                    userMessage("start"), null, settings, "{\"prepared\":true}")));

    TurnPlan input = build(baseline.threadId(), source, TurnStartReason.INPUT, List.of(user));
    assertEquals("{\"prepared\":true}", input.preparationJson());

    TurnPlan continuation =
        build(baseline.threadId(), source, TurnStartReason.CONTINUATION, List.of());
    assertNull(continuation.preparationJson());

    ThreadCommand notification =
        command(
            store,
            baseline.threadId(),
            seedCommand(
                store,
                baseline.threadId(),
                new NotificationCommandPayload(
                    new NotificationPayload(
                        TestIds.id(906),
                        NotificationKind.JOB_RESULT,
                        TestIds.id(907),
                        new JobReceipt(
                            "job",
                            JobKind.SUBAGENT,
                            JobStatus.COMPLETED,
                            "agent",
                            null,
                            null,
                            null,
                            null),
                        null))));
    TurnPlan notificationInput =
        build(baseline.threadId(), source, TurnStartReason.INPUT, List.of(notification));
    assertNull(notificationInput.preparationJson());
  }

  @Test
  void harvestsConsecutiveInputsAndNotificationForTheSameExecution() {
    var store = new InMemoryHarnessStore();
    var baseline = seedBaseline(store);
    var source = path(store, baseline.threadId());
    var settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("fake", "{}"));
    var identity =
        new TurnIdentity(
            TestIds.id(900),
            TestIds.id(901),
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(settings.agentId(), TestIds.id(901), "fake"),
            null,
            List.of(),
            baseline.rootEntryId(),
            1);
    var other =
        new TurnIdentity(
            TestIds.id(903),
            identity.actorId(),
            new UUID(0L, 999L),
            identity.agent(),
            null,
            List.of(),
            baseline.rootEntryId(),
            1);
    var payloads =
        List.of(
            new UserMessageCommandPayload(userMessage("start"), identity, null, null),
            new UserMessageCommandPayload(userMessage("append"), identity, null, null),
            new NotificationCommandPayload(
                new NotificationPayload(
                    TestIds.id(904),
                    NotificationKind.JOB_RESULT,
                    TestIds.id(905),
                    new JobReceipt(
                        "job",
                        JobKind.SUBAGENT,
                        JobStatus.COMPLETED,
                        "agent",
                        null,
                        null,
                        null,
                        null),
                    null)),
            new UserMessageCommandPayload(userMessage("another execution"), other, null, null));
    var commands =
        payloads.stream()
            .map(
                payload ->
                    command(
                        store,
                        baseline.threadId(),
                        seedCommand(store, baseline.threadId(), payload)))
            .toList();

    var plan = build(baseline.threadId(), source, TurnStartReason.INPUT, commands);

    assertEquals(commands.subList(0, 3), plan.consumedCommands());
    assertEquals(
        identity, ((TurnStartPayload) plan.candidateEntries().getFirst().payload()).identity());
    assertEquals(commands.get(3).sequence() - 1, plan.cutoffSequence());

    var history = new ArrayList<>(source.entries());
    history.addAll(plan.candidateEntries());
    history.add(
        new Entry(
            TestIds.id(9500),
            source.root().sessionId(),
            history.getLast().id(),
            new TurnEndPayload(
                plan.turnStartEntryId(),
                TurnEndOutcome.CANCELLED,
                false,
                TurnEndReason.HISTORY_CUT),
            NOW));
    var resumed =
        new TurnPlanBuilder()
            .build(
                baseline.threadId(),
                new EntryPath(history),
                TurnStartReason.INPUT,
                List.of(commands.get(2)),
                commands.get(2).sequence(),
                ids(9600),
                NOW,
                false,
                List.of(),
                null);
    assertEquals(
        identity, ((TurnStartPayload) resumed.candidateEntries().getFirst().payload()).identity());
  }

  private static TurnPlan build(
      UUID threadId,
      EntryPath sourcePath,
      TurnStartReason reason,
      List<ThreadCommand> plannedCommands) {
    return new TurnPlanBuilder()
        .build(
            threadId,
            sourcePath,
            reason,
            plannedCommands,
            2L,
            ids(8_000L),
            NOW,
            false,
            List.of(),
            null);
  }

  /** 确定性 id 分配器：planner 为 TURN_START 与每个冻结 Entry 各取一个新 id。 */
  private static Supplier<UUID> ids(long base) {
    AtomicLong sequence = new AtomicLong();
    return () -> TestIds.id(base + sequence.incrementAndGet());
  }
}
