package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextProbe;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Thread snapshot 的装配：在同一只读快照内读取 queued Commands、Driver 私有状态、Tool siblings 与 收敛事实。
 *
 * <p>只读：不获取执行树锁、不推进 version。Driver generation checkpoint 可能在 Thread version 不变时推进，因此调用方不得把 version
 * 当作完整快照 ETag。
 */
final class ThreadSnapshotReader {

  private final DriverRegistry driverRegistry;

  ThreadSnapshotReader(DriverRegistry driverRegistry) {
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
  }

  /** 同一事务内共享当前状态投影，仅按请求游标分别裁剪 Entry。 */
  List<ThreadSnapshot> readAll(
      HarnessStore.Transaction tx, ThreadState thread, List<UUID> afterEntryIds) {
    List<ThreadCommand> queued = tx.commands().listQueued(thread.id());
    var state = tx.entries().loadCurrent(thread.headEntryId());
    var context = new ThreadContextProbe(driverRegistry).probe(tx, thread, state);
    GenerationProjection generation = generationOf(context);
    requireGenerationOnPath(tx, thread, generation);
    List<ToolInvocation> toolSiblings = toolSiblingsOf(context);
    var stops = tx.stops().loadByThread(thread.id());
    var activity = ExecutionActivity.read(tx, thread, driverRegistry, state, queued, context);
    var jobs = LiveJobs.read(tx, thread, activity, driverRegistry);
    var unconfirmedExecutions =
        tx.exits().loadUnconfirmed(thread.id()).stream()
            .map(exit -> ExecutionExitAbandonment.summarize(tx, thread, exit))
            .toList();

    Map<UUID, EntrySlice> slicesByCursor = new HashMap<>();
    List<ThreadSnapshot> snapshots = new ArrayList<>(afterEntryIds.size());
    for (UUID afterEntryId : afterEntryIds) {
      EntrySlice slice =
          slicesByCursor.computeIfAbsent(
              afterEntryId,
              cursor ->
                  thread.headEntryId().equals(cursor)
                      ? new EntrySlice(cursor, List.of())
                      : tx.entries().loadSlice(thread.headEntryId(), cursor));
      snapshots.add(
          new ThreadSnapshot(
              thread,
              state,
              slice,
              queued,
              generation,
              toolSiblings,
              stops,
              unconfirmedExecutions,
              activity.status(),
              activity.identity(),
              jobs));
    }
    return List.copyOf(snapshots);
  }

  /** Driver 声明的请求 / 结果 head 必须仍在 Thread 路径上，否则持久化事实已被破坏。 */
  private static void requireGenerationOnPath(
      HarnessStore.Transaction tx, ThreadState thread, GenerationProjection generation) {
    if (generation == null) {
      return;
    }
    if (!tx.entries().isAncestor(thread.headEntryId(), generation.requestHeadEntryId())) {
      throw new IllegalStateException(
          "driver generation request head "
              + generation.requestHeadEntryId()
              + " is not on the thread path");
    }
    if (generation.resultEntryId() != null
        && !tx.entries().isAncestor(thread.headEntryId(), generation.resultEntryId())) {
      throw new IllegalStateException(
          "driver generation result entry "
              + generation.resultEntryId()
              + " is not on the thread path");
    }
  }

  static GenerationProjection generationOf(ThreadContext context) {
    return switch (context) {
      case ThreadContext.GenerationActive active -> active.driverState().projection();
      case ThreadContext.GenerationTerminalPending pending -> pending.driverState().projection();
      default -> null;
    };
  }

  private static List<ToolInvocation> toolSiblingsOf(ThreadContext context) {
    return switch (context) {
      case ThreadContext.ToolActive active -> active.siblings();
      case ThreadContext.ToolTerminalPending pending -> pending.siblings();
      default -> List.of();
    };
  }
}
