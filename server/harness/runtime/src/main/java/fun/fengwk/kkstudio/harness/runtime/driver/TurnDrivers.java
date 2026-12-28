package fun.fengwk.kkstudio.harness.runtime.driver;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.NoDriverState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.Objects;
import java.util.UUID;

/**
 * The single driver-routing rule for an existing Thread: the driver of the Thread's own open TURN_START or open
 * COMPACTION_START, else its most recently closed TURN_START. A Thread with none has no driver state.
 */
public final class TurnDrivers {

  private TurnDrivers() {}

  /** Most recent non-null identity of a turn owned by the given Thread. */
  public static TurnIdentity latestOwnedIdentity(EntryCurrentState state, UUID threadId) {
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(threadId, "threadId");
    Entry entry =
        state.openTurnStartEntry() != null
            ? state.openTurnStartEntry()
            : state.openCompactionStartEntry() != null
                ? state.openCompactionStartEntry()
                : state.referencedTurnStartEntry();
    if (entry != null
        && entry.payload() instanceof HistoryStartPayload start
        && threadId.equals(start.ownerThreadId())
        && start.identity() != null) {
      return start.identity();
    }
    return null;
  }

  /** Driver selected by the Thread's own most recent executable turn, or null when it has none. */
  public static AgentDriver driver(
      EntryCurrentState state, UUID threadId, DriverRegistry registry) {
    Objects.requireNonNull(registry, "registry");
    TurnIdentity identity = latestOwnedIdentity(state, threadId);
    return identity == null ? null : registry.of(identity);
  }

  /** 只读当前 Driver 状态；Thread 没有自己的可执行 Turn 时为 {@link NoDriverState#INSTANCE}。 */
  public static LockedDriverState readState(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryCurrentState state,
      DriverRegistry registry) {
    AgentDriver driver = driver(state, thread.id(), registry);
    return driver == null
        ? NoDriverState.INSTANCE
        : driver.readState(DriverCommits.storageOf(tx, driver.id()), thread, state);
  }

  /** 锁定当前 Driver 状态；Thread 没有自己的可执行 Turn 时为 {@link NoDriverState#INSTANCE}。 */
  public static LockedDriverState lockState(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryCurrentState state,
      DriverRegistry registry) {
    AgentDriver driver = driver(state, thread.id(), registry);
    return driver == null
        ? NoDriverState.INSTANCE
        : driver.lockState(DriverCommits.storageOf(tx, driver.id()), thread, state);
  }
}
