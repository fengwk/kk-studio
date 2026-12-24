package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assertStopped;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.targetReceipt;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** StopCommand / StopResult record 校验：每一种被拒绝的形态都精确一致；并通过真实 Stop 验证 STOPPED TURN_END 持久化幂等键。 */
class StopRecordsTest {

  private static final ThreadState THREAD =
      new ThreadState(
          id(1L),
          id(2L),
          null,
          id(3L),
          CREATION_REQUEST_HASH,
          "main",
          id(1L),
          null,
          ThreadKind.USER,
          ThreadConstraints.NONE,
          ThreadExecutionControl.RUNNABLE,
          0,
          1,
          0,
          Instant.ofEpochMilli(1),
          Instant.ofEpochMilli(1));

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime =
        HarnessRuntimeTestSupport.runtime(
            store, Clock.fixed(Instant.ofEpochMilli(3_000), ZoneOffset.UTC));
  }

  @Test
  void stopCommandRejectsInvalidShapes() {
    assertThrows(NullPointerException.class, () -> new StopCommand(null, id(1L), 0));
    assertThrows(NullPointerException.class, () -> new StopCommand(id(1L), null, 0));
    assertThrows(IllegalArgumentException.class, () -> new StopCommand(id(1L), id(1L), -1));
  }

  @Test
  void stopCommandAccessorsRoundTrip() {
    StopCommand command = new StopCommand(id(7L), id(8L), 42);
    assertEquals(id(7L), command.threadId());
    assertEquals(id(8L), command.stopRequestId());
    assertEquals(42L, command.expectedVersion());
  }

  @Test
  void stopResultRejectsInvalidShapes() {
    assertThrows(NullPointerException.class, () -> new StopResult(true, null, List.of()));
    assertThrows(NullPointerException.class, () -> new StopResult(false, THREAD, null));
  }

  @Test
  void stopResultValidShapesRoundTrip() {
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(THREAD.id(), id(4L), id(3L), 2, List.of());
    StopResult stopped = new StopResult(false, THREAD, List.of(receipt));
    assertFalse(stopped.replayed());
    assertEquals(THREAD, stopped.thread());
    assertEquals(id(3L), targetReceipt(stopped).stoppedTurnEndEntryId());
    assertEquals(2, targetReceipt(stopped).cancelledCommandCount());
    assertEquals(1, stopped.stoppedThreads().size());

    // replay：replayed=true 且返回持久保存的同一集合，thread 仍是请求目标的权威投影。
    StopResult replayed = new StopResult(true, THREAD, List.of(receipt));
    assertTrue(replayed.replayed());
    assertEquals(id(3L), targetReceipt(replayed).stoppedTurnEndEntryId());
  }

  @Test
  void stopCommitCarriesEveryLocalCancellation() {
    StopResult result =
        new StopResult(
            false,
            THREAD,
            List.of(new StoppedThreadReceipt(THREAD.id(), id(4L), id(3L), 0, List.of())));
    // Commit 同时承载任意数量的 Driver / Tool 本地取消（父与多子混合执行），不做单类型截断。
    StopControl.Commit commit = new StopControl.Commit(result, List.of(id(1L)), List.of(id(2L)));
    assertEquals(List.of(id(1L)), commit.driverExecutionIds());
    assertEquals(List.of(id(2L)), commit.toolExecutionIds());
    assertThrows(NullPointerException.class, () -> new StopControl.Commit(null, null, List.of()));
    assertThrows(NullPointerException.class, () -> new StopControl.Commit(result, null, null));
  }

  /** stopRequestId 作为 closeRequestId 原样持久化到 STOPPED TURN_END，并端到端贯穿一次真实 Stop 事务。 */
  @Test
  void stopRequestIdIsPersistedAsTheTurnEndCloseRequestId() {
    var baseline = HarnessRuntimeTestSupport.seedOpenTurn(store);
    UUID stopRequestId = id(8L);
    StopResult result =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime, new StopCommand(baseline.threadId(), stopRequestId, 0)));
    assertStopped(result);
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(result.thread().headEntryId()));
    TurnEndPayload end = (TurnEndPayload) path.head().payload();
    assertEquals(stopRequestId, end.closeRequestId());
  }

  @Test
  void constructorsRequireCompleteControlDependenciesAndExposeOptionalExecutionWiring()
      throws Exception {
    // HarnessRuntime 的 public wiring surface 必须精确保持为 control-only 与 execution-wired 两种。
    assertEquals(
        2L,
        Arrays.stream(HarnessRuntime.class.getDeclaredConstructors())
            .filter(constructor -> Modifier.isPublic(constructor.getModifiers()))
            .count());
    DriverRegistry registry = new DriverRegistry(List.of(new FakeAgentDriver()));
    assertTrue(
        Modifier.isPublic(
            HarnessRuntime.class
                .getDeclaredConstructor(
                    HarnessStore.class, DriverRegistry.class, CompactionConfigProvider.class)
                .getModifiers()));
    assertTrue(
        Modifier.isPublic(
            HarnessRuntime.class
                .getDeclaredConstructor(
                    HarnessStore.class,
                    DriverRegistry.class,
                    CompactionConfigProvider.class,
                    Consumer.class,
                    Consumer.class,
                    Consumer.class)
                .getModifiers()));
    assertThrows(
        NoSuchMethodException.class,
        () -> HarnessRuntime.class.getDeclaredConstructor(HarnessStore.class));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessRuntime(
                store,
                (DriverRegistry) null,
                HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER));
    assertThrows(NullPointerException.class, () -> new HarnessRuntime(store, registry, null));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessRuntime(
                store,
                registry,
                HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER,
                (Consumer<UUID>) null,
                ignored -> {},
                ignored -> {}));
    assertThrows(
        NullPointerException.class,
        () ->
            new HarnessRuntime(
                store,
                registry,
                HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER,
                ignored -> {},
                (Consumer<UUID>) null,
                ignored -> {}));
  }
}
