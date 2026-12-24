package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextClassifier;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.NoDriverState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Objects;

/**
 * 小型 HarnessStore transaction 辅助工具，被所有 control-plane 入口共用。
 *
 * <p>从调用方已锁定的 Thread 出发，只加载当前 {@link EntryCurrentState}，经 {@link AgentDriver#lockState} 取得中立的
 * Runtime 视图，并仅在当前 Assistant head 上加载/锁定 Tool siblings；随后在已锁定的行上运行纯 {@link
 * ThreadContextClassifier}。公共工具操作使用 {@link #loadTools(HarnessStore.Transaction, ThreadState)}，不读取
 * Driver，也不加载完整历史。
 */
final class ThreadContextLock {

  private static final ThreadContextClassifier CLASSIFIER = new ThreadContextClassifier();

  private ThreadContextLock() {}

  static LockedThreadContext load(
      HarnessStore.Transaction tx, ThreadState thread, DriverRegistry registry) {
    EntryCurrentState state = tx.entries().loadCurrent(thread.headEntryId());
    return load(tx, thread, state, registry);
  }

  static LockedThreadContext load(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryCurrentState state,
      DriverRegistry registry) {
    Objects.requireNonNull(registry, "registry");
    LockedDriverState driverState = TurnDrivers.lockState(tx, thread, state, registry);
    List<ToolInvocation> siblings = List.of();
    if (state.openTurnStart().isPresent() && assistantHead(state)) {
      siblings =
          tx.tools().lockByAssistantEntry(state.head().id()).stream()
              .filter(
                  sibling ->
                      sibling.threadId().equals(thread.id())
                          && sibling
                              .turnStartEntryId()
                              .equals(state.openTurnStart().orElseThrow().id())
                          && sibling.assistantEntryId().equals(state.head().id()))
              .toList();
    }
    ThreadContext context = CLASSIFIER.classify(thread, state, driverState, siblings);
    return new LockedThreadContext(state, context, driverState);
  }

  /** 公共 Tool 分类：只加载并锁定 Thread 与 Tool siblings，不读取 Driver，也不加载完整历史。 */
  static LockedThreadContext loadTools(HarnessStore.Transaction tx, ThreadState thread) {
    EntryCurrentState state = tx.entries().loadCurrent(thread.headEntryId());
    List<ToolInvocation> siblings =
        state.openTurnStart().isPresent() && assistantHead(state)
            ? tx.tools().lockByAssistantEntry(state.head().id()).stream()
                .filter(
                    sibling ->
                        sibling.threadId().equals(thread.id())
                            && sibling
                                .turnStartEntryId()
                                .equals(state.openTurnStart().orElseThrow().id())
                            && sibling.assistantEntryId().equals(state.head().id()))
                .toList()
            : List.of();
    ThreadContext context = CLASSIFIER.classify(thread, state, NoDriverState.INSTANCE, siblings);
    return new LockedThreadContext(state, context, NoDriverState.INSTANCE);
  }

  private static boolean assistantHead(EntryCurrentState state) {
    return state.head().payload() instanceof MessagePayload message
        && message.message().role() == AgentMessageRole.ASSISTANT;
  }
}
