package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.driver.CompactionResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 压缩子执行的启动：自动压缩与手动压缩共用，直接写入同 Session 的压缩分支、首条命令与 {@link JoinDelivery#SETTLE_OWNER_TURN} Join。
 *
 * <p>压缩子 Thread 以 {@link ThreadKind#COMPACTION} 创建，不计入子任务并发额度；其冻结的输出上限等于父压缩 turn 冻结的
 * outputBudget。调用方已持有父执行树的锁（含父 Thread），并已确认父可压缩、无活动压缩且切点位于当前路径。
 */
public final class CompactionChildSpawn {

  private CompactionChildSpawn() {}

  /** Starts a child whose first executable turn inherits the exact frozen identity. */
  public static CompactionStart start(
      HarnessStore.Transaction tx,
      ThreadState parentThread,
      CompactionResolution resolved,
      CompactionPreparation preparation,
      DriverRegistry driverRegistry,
      TurnIdentity identity,
      BranchSettings childSettings) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(parentThread, "parentThread");
    Objects.requireNonNull(resolved, "resolved");
    Objects.requireNonNull(preparation, "preparation");
    Objects.requireNonNull(driverRegistry, "driverRegistry");
    Objects.requireNonNull(childSettings, "childSettings");
    if (childSettings.execution() != null) {
      driverRegistry.validate(childSettings.execution());
    }

    UUID sessionId = parentThread.sessionId();
    UUID threadId = tx.nextId();
    UUID ticketId = tx.nextId();

    String prompt = CompactionBranchPrompts.instruction(resolved.outputBudget());
    CustomMessageCommandPayload payload =
        new CustomMessageCommandPayload(AgentMessage.user(prompt), identity);
    String requestHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
    int outputCap = (int) Math.min(resolved.outputBudget(), Integer.MAX_VALUE);
    Instant now = tx.now();

    UUID settingsEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                settingsEntryId,
                sessionId,
                preparation.cutEntryId(),
                new SettingsPayload(childSettings, threadId),
                now));
    ThreadState thread =
        new ThreadState(
            threadId,
            sessionId,
            parentThread.id(),
            settingsEntryId,
            ThreadCreationRequestHash.forSameSessionBranch(
                sessionId,
                preparation.cutEntryId(),
                threadId,
                parentThread.id(),
                childSettings,
                ThreadKind.COMPACTION,
                new ThreadConstraints(outputCap, false),
                ticketId,
                requestHash),
            "Compaction",
            parentThread.rootThreadId(),
            null,
            ThreadKind.COMPACTION,
            new ThreadConstraints(outputCap, false),
            ThreadExecutionControl.RUNNABLE,
            0L,
            1L,
            0,
            now,
            now);
    tx.threads().insert(thread);
    var command = ThreadInputs.accept(tx, thread, payload, ticketId, requestHash, null, false, now);
    tx.joins()
        .insert(
            new ThreadJoin(
                ticketId,
                requestHash,
                parentThread.id(),
                threadId,
                command.sequence(),
                null,
                0,
                null,
                null,
                null,
                now,
                now,
                JoinDelivery.SETTLE_OWNER_TURN,
                "Compact conversation",
                null));

    return new CompactionStart(
        CompactionMode.SUMMARY,
        preparation.trigger(),
        resolved.outputBudget(),
        preparation.cutEntryId(),
        threadId,
        ticketId);
  }
}
