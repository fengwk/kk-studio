package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 根控制面 API 的 Value-record 校验分支、类型化异常与最终 record 形状。 */
class HarnessRuntimeApiRecordsTest {

  @Test
  void turnIdentityCopiesDelegationPathAndAllowsNullablePlacement() {
    List<UUID> path = new ArrayList<>();
    path.add(TestIds.id(2));
    var agent = new TurnIdentity.AgentRef(TestIds.id(3), TestIds.id(4), "builtin");
    var identity =
        new TurnIdentity(
            TestIds.id(1), TestIds.id(5), TestIds.id(6), agent, null, path, TestIds.id(7), 0);
    path.add(TestIds.id(8));
    assertEquals(List.of(TestIds.id(2)), identity.delegationPath());
    assertNull(identity.placement());
    assertThrows(
        UnsupportedOperationException.class, () -> identity.delegationPath().add(TestIds.id(9)));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnIdentity(
                TestIds.id(1), TestIds.id(5), null, agent, null, List.of(), TestIds.id(7), 0));
    assertThrows(
        NullPointerException.class,
        () ->
            new TurnIdentity(
                TestIds.id(1), TestIds.id(5), TestIds.id(6), agent, null, null, TestIds.id(7), 0));
  }

  @Test
  void manualCompactionRecordsValidateTheirShapes() {
    assertTrue(ManualCompactionAvailability.enabled().available());
    ManualCompactionAvailability disabled =
        ManualCompactionAvailability.disabled(
            ManualCompactionAvailability.DisabledReason.THREAD_BUSY);
    assertEquals(
        ManualCompactionAvailability.DisabledReason.THREAD_BUSY, disabled.disabledReason());
    assertThrows(NullPointerException.class, () -> ManualCompactionAvailability.disabled(null));

    TurnIdentity.AgentRef agent =
        new TurnIdentity.AgentRef(TestIds.id(7), TestIds.id(8), "builtin");
    TurnIdentity.Placement placement =
        new TurnIdentity.Placement(TestIds.id(9), new UUID(0L, 998L), "/work");
    assertThrows(
        NullPointerException.class,
        () ->
            new CompactThreadCommand.Idle(
                null, TestIds.id(8), TestIds.id(11), agent, placement, new UUID(0L, 999L), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new CompactThreadCommand.Idle(
                TestIds.id(10), null, TestIds.id(11), agent, placement, new UUID(0L, 999L), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new CompactThreadCommand.Idle(
                TestIds.id(10), TestIds.id(8), null, agent, placement, new UUID(0L, 999L), null));
    assertThrows(
        NullPointerException.class,
        () ->
            new CompactThreadCommand.Idle(
                TestIds.id(10),
                TestIds.id(8),
                TestIds.id(11),
                null,
                placement,
                new UUID(0L, 999L),
                null));
    CompactThreadCommand.Idle unplaced =
        new CompactThreadCommand.Idle(
            TestIds.id(10), TestIds.id(8), TestIds.id(11), agent, null, new UUID(0L, 999L), null);
    assertNull(unplaced.placement());
    assertThrows(
        NullPointerException.class,
        () ->
            new CompactThreadCommand.Idle(
                TestIds.id(10), TestIds.id(8), TestIds.id(11), agent, placement, null, null));
    CompactThreadCommand.Idle idle =
        new CompactThreadCommand.Idle(
            TestIds.id(10),
            TestIds.id(8),
            TestIds.id(11),
            agent,
            placement,
            new UUID(0L, 999L),
            null);
    assertEquals(TestIds.id(10), idle.threadId());
    assertEquals(TestIds.id(8), idle.actorId());
    assertEquals(TestIds.id(11), idle.expectedHeadEntryId());
    assertEquals(agent, idle.agent());
    assertEquals(placement, idle.placement());
    assertEquals(new UUID(0L, 999L), idle.spaceId());

    ThreadState thread =
        HarnessRuntimeTestSupport.thread(TestIds.id(1), TestIds.id(2), TestIds.id(3));
    var turnId = TestIds.id(4);
    var turnStartEntryId = TestIds.id(5);
    var childThreadId = TestIds.id(6);
    CompactThreadResult result =
        new CompactThreadResult(thread, turnId, turnStartEntryId, childThreadId);
    assertEquals(thread, result.thread());
    assertEquals(turnId, result.turnId());
    assertEquals(turnStartEntryId, result.turnStartEntryId());
    assertEquals(childThreadId, result.childThreadId());
    assertThrows(
        NullPointerException.class,
        () -> new CompactThreadResult(null, turnId, turnStartEntryId, childThreadId));
    assertThrows(
        NullPointerException.class,
        () -> new CompactThreadResult(thread, null, turnStartEntryId, childThreadId));
    assertThrows(
        NullPointerException.class,
        () -> new CompactThreadResult(thread, turnId, null, childThreadId));
  }

  @Test
  void acceptCommandsThreadTargetValidatesItsShape() {
    // THREAD cursor 可省略（纯 USER_MESSAGE 按邮箱尾部入队）但必须成对；非空 sequence 必须为正。
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptCommandsTarget.Thread(TestIds.id(1), null, 1L));
    assertThrows(
        NullPointerException.class, () -> new AcceptCommandsTarget.Thread(null, TestIds.id(2), 1));
    AcceptCommandsTarget.Thread cursorless =
        new AcceptCommandsTarget.Thread(TestIds.id(1), null, null);
    assertFalse(cursorless.hasCursor());
    AcceptCommandsTarget.Thread cursor =
        new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), 1L);
    assertTrue(cursor.hasCursor());
  }

  @Test
  void acceptCommandsCommandRequiresATargetAndCommandBatch() {
    assertThrows(
        NullPointerException.class,
        () -> new AcceptCommandsCommand(null, List.of(userMessageCommand(TestIds.id(1), "a"))));
    // 空命令 batch 被拒。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AcceptCommandsCommand(
                new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), 5), List.of()));
    // 重复 idempotencyKey 被拒。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AcceptCommandsCommand(
                new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), 5),
                List.of(
                    userMessageCommand(TestIds.id(1), "a"),
                    userMessageCommand(TestIds.id(1), "b"))));
    // 防御性拷贝：外部 List 变更不影响已构造 command。
    List<NewThreadCommand> mutable =
        new ArrayList<>(List.of(userMessageCommand(TestIds.id(1), "a")));
    AcceptCommandsCommand command =
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.Thread(TestIds.id(1), TestIds.id(2), 5), mutable);
    mutable.clear();
    assertEquals(1, command.commands().size());
    AcceptCommandsTarget.Thread target = (AcceptCommandsTarget.Thread) command.target();
    assertEquals(5L, target.expectedNextCommandSequence());
    assertEquals(TestIds.id(2), target.expectedHeadEntryId());
  }

  @Test
  void acceptedCommandsValidatesConsistencyAndCopiesCommands() {
    Session session = new Session(TestIds.id(1), "session-00000000000000000000000000000001", T0);
    Entry root = new Entry(TestIds.id(2), TestIds.id(1), null, new RootPayload(settings()), T0);
    ThreadState thread =
        HarnessRuntimeTestSupport.thread(TestIds.id(3), TestIds.id(1), TestIds.id(2));
    ThreadCommand inserted =
        new ThreadCommand(
            thread.id(),
            1,
            userMessagePayload("a"),
            TestIds.id(1),
            ThreadCommandPayloadJsonCodec.requestHash(userMessagePayload("a")),
            null,
            null,
            null,
            T0);
    List<ThreadCommand> commands = new ArrayList<>(List.of(inserted));
    AcceptedCommands result = new AcceptedCommands(session, root, thread, commands, false);
    commands.clear();
    // 防御性拷贝：外部 List 变更不影响结果。
    assertEquals(1, result.acceptedCommands().size());
    assertEquals(session, result.session());
    assertEquals(root, result.rootEntry());
    assertEquals(thread, result.thread());
    assertThrows(
        NullPointerException.class,
        () -> new AcceptedCommands(null, root, thread, List.of(inserted), false));
    assertThrows(
        NullPointerException.class,
        () -> new AcceptedCommands(session, null, thread, List.of(inserted), false));
    assertThrows(
        NullPointerException.class,
        () -> new AcceptedCommands(session, root, null, List.of(inserted), false));
    // 空 acceptedCommands 被拒。
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(session, root, thread, List.of(), false));
    // 不属于返回 thread 的 command 被拒。
    ThreadCommand foreign =
        new ThreadCommand(
            TestIds.id(99),
            1,
            userMessagePayload("a"),
            TestIds.id(1),
            ThreadCommandPayloadJsonCodec.requestHash(userMessagePayload("a")),
            null,
            null,
            null,
            T0);
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(session, root, thread, List.of(foreign), false));
    // root 必须属于结果 session。
    Session other = new Session(TestIds.id(50), "session-00000000000000000000000000000050", T0);
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(other, root, thread, List.of(inserted), false));
    // root 必须是 ROOT payload（非 ROOT entry 被拒）。
    Entry nonRoot =
        HarnessRuntimeTestSupport.userMessageEntry(TestIds.id(5), TestIds.id(1), TestIds.id(2), T0);
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(session, nonRoot, thread, List.of(inserted), false));
    // thread 必须属于结果 session。
    ThreadState foreignSessionThread =
        HarnessRuntimeTestSupport.thread(TestIds.id(3), TestIds.id(51), TestIds.id(2));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(session, root, foreignSessionThread, List.of(inserted), false));
    // acceptedCommands sequence 必须严格递增。
    ThreadCommand later =
        new ThreadCommand(
            thread.id(),
            5,
            userMessagePayload("later"),
            TestIds.id(2),
            ThreadCommandPayloadJsonCodec.requestHash(userMessagePayload("later")),
            null,
            null,
            null,
            T0);
    assertThrows(
        IllegalArgumentException.class,
        () -> new AcceptedCommands(session, root, thread, List.of(later, inserted), false));
  }

  /** CancelledThreadInput：sequence 必须为正，identity 与 payload 非空。 */
  @Test
  void cancelledThreadInputValidatesShape() {
    ThreadCommandPayload payload = userMessagePayload("hi");
    CancelledThreadInput input = new CancelledThreadInput(3L, TestIds.id(7), payload);
    assertEquals(3L, input.sequence());
    assertEquals(TestIds.id(7), input.idempotencyKey());
    assertEquals(payload, input.payload());
    assertThrows(
        IllegalArgumentException.class, () -> new CancelledThreadInput(0L, TestIds.id(7), payload));
    assertThrows(NullPointerException.class, () -> new CancelledThreadInput(1L, null, payload));
    assertThrows(
        NullPointerException.class, () -> new CancelledThreadInput(1L, TestIds.id(7), null));
  }

  /** StopResult / StoppedThreadReceipt 最终形状：replayed + 权威 Thread + 每节点持久回执。 */
  @Test
  void stopResultFinalShapeRoundTrips() {
    ThreadState thread = storeThread();
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(
            thread.id(),
            TestIds.id(2),
            TestIds.id(3),
            1,
            List.of(new CancelledThreadInput(1L, TestIds.id(9), userMessagePayload("x"))));
    StopResult stopped = new StopResult(false, thread, List.of(receipt));
    assertFalse(stopped.replayed());
    assertEquals(thread.id(), stopped.thread().id());
    assertEquals(TestIds.id(2), stopped.stoppedThreads().getFirst().stopRequestId());
    assertEquals(1, stopped.stoppedThreads().getFirst().cancelledCommandCount());

    StopResult replay = new StopResult(true, thread, List.of());
    assertTrue(replay.replayed());

    // cancelledCommandCount 必须非负。
    assertThrows(
        IllegalArgumentException.class,
        () -> new StoppedThreadReceipt(thread.id(), TestIds.id(2), null, -1, List.of()));
    // cancelledInputs 必须 sequence 严格递增（不变量拒绝乱序/非单调）。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StoppedThreadReceipt(
                thread.id(),
                TestIds.id(2),
                null,
                2,
                List.of(
                    new CancelledThreadInput(2L, TestIds.id(9), userMessagePayload("a")),
                    new CancelledThreadInput(1L, TestIds.id(9), userMessagePayload("b")))));
    // 输入数量不得超过 cancelledCommandCount。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new StoppedThreadReceipt(
                thread.id(),
                TestIds.id(2),
                null,
                0,
                List.of(new CancelledThreadInput(1L, TestIds.id(9), userMessagePayload("a")))));
  }

  /** ThreadState 最终形状：creationRequestHash/sessionId 不可变，任何可见变更 version 严格 +1。 */
  @Test
  void threadStateFinalShapeIsImmutableAndHashGuarded() {
    ThreadState thread = storeThread();
    // 非法 hash 被拒。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadState(
                thread.id(),
                thread.sessionId(),
                thread.parentThreadId(),
                thread.headEntryId(),
                "not-a-hash",
                thread.name(),
                thread.id(),
                null,
                ThreadKind.SUBAGENT,
                ThreadConstraints.NONE,
                thread.executionControl(),
                0L,
                1,
                0,
                thread.createdAt(),
                thread.updatedAt()));
    // exact replay 被接受，身份字段变更被拒。
    ThreadState equal =
        new ThreadState(
            thread.id(),
            thread.sessionId(),
            thread.parentThreadId(),
            thread.headEntryId(),
            thread.creationRequestHash(),
            thread.name(),
            thread.rootThreadId(),
            thread.yoloEnabledBy(),
            thread.kind(),
            thread.constraints(),
            thread.executionControl(),
            0L,
            1,
            0,
            thread.createdAt(),
            thread.updatedAt());
    ThreadState.validateTransition(thread, equal);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ThreadState.validateTransition(
                thread,
                new ThreadState(
                    thread.id(),
                    TestIds.id(99),
                    thread.parentThreadId(),
                    thread.headEntryId(),
                    thread.creationRequestHash(),
                    thread.name(),
                    thread.rootThreadId(),
                    thread.yoloEnabledBy(),
                    thread.kind(),
                    thread.constraints(),
                    thread.executionControl(),
                    0L,
                    1,
                    0,
                    thread.createdAt(),
                    thread.updatedAt())));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ThreadState.validateTransition(
                thread,
                new ThreadState(
                    thread.id(),
                    thread.sessionId(),
                    thread.parentThreadId(),
                    thread.headEntryId(),
                    "9999999999999999999999999999999999999999999999999999999999999999",
                    thread.name(),
                    thread.rootThreadId(),
                    thread.yoloEnabledBy(),
                    thread.kind(),
                    thread.constraints(),
                    thread.executionControl(),
                    0L,
                    1,
                    0,
                    thread.createdAt(),
                    thread.updatedAt())));
    // 任何可见变更（YOLO/head/seq）都必须 version +1；setRootYolo 自身恰好 bump 一次是可接受的精确迁移。
    ThreadState bumped = thread.setRootYolo(TestIds.id(99), T0.plusMillis(1));
    assertEquals(1L, bumped.version());
    ThreadState.validateTransition(thread, bumped);
    // 显式构造 yolo 变更但 version 未 +1 的候选必须被拒。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ThreadState.validateTransition(
                thread,
                new ThreadState(
                    thread.id(),
                    thread.sessionId(),
                    thread.parentThreadId(),
                    thread.headEntryId(),
                    thread.creationRequestHash(),
                    thread.name(),
                    thread.id(),
                    TestIds.id(99),
                    ThreadKind.SUBAGENT,
                    ThreadConstraints.NONE,
                    thread.executionControl(),
                    0L,
                    1,
                    0,
                    thread.createdAt(),
                    T0.plusMillis(1))));
    assertEquals(thread.sessionId(), bumped.sessionId());
    assertEquals(thread.creationRequestHash(), bumped.creationRequestHash());
  }

  /** ThreadCommand 最终形状：stopRequestId 取消回单与 QUEUED→CANCELLED 迁移。 */
  @Test
  void threadCommandFinalShapePairsCancelReceipt() {
    ThreadCommand queued =
        new ThreadCommand(
            TestIds.id(1),
            1,
            userMessagePayload("a"),
            TestIds.id(2),
            ThreadCommandPayloadJsonCodec.requestHash(userMessagePayload("a")),
            null,
            null,
            null,
            T0);
    assertEquals(ThreadCommandState.QUEUED, queued.state());
    assertNotEquals(queued.requestHash(), "");

    ThreadCommand cancelled = queued.cancel(TestIds.id(9), T0.plusMillis(1));
    assertEquals(ThreadCommandState.CANCELLED, cancelled.state());
    assertEquals(TestIds.id(9), cancelled.stopRequestId());
    assertEquals(T0.plusMillis(1), cancelled.cancelledAt());

    // 取消与消费 marker 互斥。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                TestIds.id(1),
                1,
                userMessagePayload("a"),
                TestIds.id(2),
                queued.requestHash(),
                TestIds.id(3),
                TestIds.id(9),
                T0.plusMillis(1),
                T0));
    // stopRequestId 必须与 cancelledAt 成对。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                TestIds.id(1),
                1,
                userMessagePayload("a"),
                TestIds.id(2),
                queued.requestHash(),
                null,
                TestIds.id(9),
                null,
                T0));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadCommand(
                TestIds.id(1),
                1,
                userMessagePayload("a"),
                TestIds.id(2),
                queued.requestHash(),
                null,
                null,
                T0.plusMillis(1),
                T0));
  }

  @Test
  void threadSnapshotDefensiveCopiesAndValidates() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(thread.headEntryId()));
    List<ThreadCommand> queued =
        List.of(
            new ThreadCommand(
                thread.id(),
                1,
                userMessagePayload("a"),
                TestIds.id(1),
                ThreadCommandPayloadJsonCodec.requestHash(userMessagePayload("a")),
                null,
                null,
                null,
                T0));
    ThreadSnapshot snapshot =
        new ThreadSnapshot(
            thread,
            EntryCurrentState.from(path),
            new EntrySlice(null, path.entries()),
            queued,
            null,
            List.of(),
            List.of(),
            List.of(),
            ThreadRuntimeStatus.IDLE,
            null,
            List.of());
    assertEquals(1, snapshot.queuedCommands().size());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.queuedCommands().add(null));
    assertThrows(UnsupportedOperationException.class, () -> snapshot.toolSiblings().add(null));

    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadSnapshot(
                null,
                EntryCurrentState.from(path),
                new EntrySlice(null, path.entries()),
                queued,
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadSnapshot(
                thread,
                null,
                new EntrySlice(null, path.entries()),
                queued,
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadSnapshot(
                thread,
                EntryCurrentState.from(path),
                new EntrySlice(null, path.entries()),
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadSnapshot(
                thread,
                EntryCurrentState.from(path),
                new EntrySlice(null, path.entries()),
                queued,
                null,
                null,
                List.of(),
                List.of(),
                ThreadRuntimeStatus.IDLE,
                null,
                List.of()));
  }

  private static ThreadState storeThread() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    return store.transaction(
        tx -> {
          tx.sessions()
              .insert(new Session(TestIds.id(1), "session-00000000000000000000000000000001", T0));
          tx.entries()
              .insert(
                  new Entry(TestIds.id(2), TestIds.id(1), null, new RootPayload(settings()), T0));
          ThreadState thread =
              HarnessRuntimeTestSupport.thread(TestIds.id(3), TestIds.id(1), TestIds.id(2));
          tx.threads().insert(thread);
          return thread;
        });
  }
}
