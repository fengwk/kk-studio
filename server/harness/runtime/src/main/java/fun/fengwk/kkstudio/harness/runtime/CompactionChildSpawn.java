package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.driver.CompactionResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 压缩子执行的启动：自动压缩与手动压缩共用，经统一的 {@link AgentSpawner} 创建子 Thread 与 {@link
 * JoinDelivery#SETTLE_OWNER_TURN} 票据。
 *
 * <p>压缩子 Thread 以 {@link ThreadKind#COMPACTION} 创建，不计入子任务并发额度；其冻结约束为：输出上限等于父压缩 turn 冻结的
 * outputBudget、不允许自动压缩（后代经约束合并同样不允许）。调用方已持有父执行树的锁（含父 Thread）。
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

    UUID sessionId = parentThread.sessionId();
    UUID threadId = tx.nextId();
    UUID ticketId = tx.nextId();

    String prompt = CompactionBranchPrompts.instruction(resolved.outputBudget());
    CustomMessageCommandPayload payload =
        new CustomMessageCommandPayload(AgentMessage.user(prompt), identity);
    String requestHash = ThreadCommandPayloadJsonCodec.requestHash(payload);
    NewThreadCommand command = new NewThreadCommand(payload, ticketId, requestHash);

    int outputCap = (int) Math.min(resolved.outputBudget(), Integer.MAX_VALUE);
    AgentSpawner.spawnCompactionChild(
        tx,
        new SpawnRequest(
            threadId,
            sessionId,
            childSettings,
            List.of(command),
            parentThread.id(),
            null,
            null,
            false,
            new ThreadConstraints(outputCap, false),
            ThreadKind.COMPACTION,
            JoinDelivery.SETTLE_OWNER_TURN,
            SpawnRequest.Budget.unlimited(),
            ticketId,
            requestHash,
            new SpawnRequest.SameSessionBranch(preparation.cutEntryId()),
            "Compact conversation",
            null),
        driverRegistry,
        preparation.trigger());

    return new CompactionStart(
        CompactionMode.SUMMARY,
        preparation.trigger(),
        resolved.outputBudget(),
        preparation.cutEntryId(),
        threadId,
        ticketId);
  }
}
