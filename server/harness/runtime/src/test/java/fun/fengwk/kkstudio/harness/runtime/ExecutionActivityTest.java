package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.assistantEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageEntry;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

class ExecutionActivityTest {
  static Stream<ExecutionActivity.Facts> truthTable() {
    return IntStream.range(0, 256)
        .mapToObj(
            bits ->
                new ExecutionActivity.Facts(
                    bit(bits, 0),
                    bit(bits, 1),
                    bit(bits, 2),
                    bit(bits, 3),
                    bit(bits, 4),
                    bit(bits, 5) ? 1 : 0,
                    bit(bits, 6),
                    bit(bits, 7)));
  }

  private static boolean bit(int bits, int index) {
    return (bits & (1 << index)) != 0;
  }

  @ParameterizedTest
  @MethodSource("truthTable")
  void evaluatesAll256Combinations(ExecutionActivity.Facts f) {
    // 独立按候选状态的必要条件分类，而非复制生产分支顺序。
    boolean jobs = f.liveChildJobs() != 0 || f.driverWaiting();
    boolean pending = f.continuationDue() || f.ownerCompaction() || f.inputDemand();
    boolean waiting = !f.activeStep() && !f.stopped() && jobs && !pending;
    boolean exitPending =
        !f.activeStep()
            && ((f.stopped() && (jobs || f.unconfirmedExit()))
                || (!f.stopped() && !jobs && f.unconfirmedExit()));
    boolean idle =
        !f.activeStep()
            && (f.stopped()
                ? !jobs && !f.unconfirmedExit() && !f.ownerCompaction()
                : !jobs && !f.unconfirmedExit() && !pending);
    var expected =
        waiting
            ? ThreadRuntimeStatus.WAITING
            : exitPending
                ? ThreadRuntimeStatus.EXIT_PENDING
                : idle ? ThreadRuntimeStatus.IDLE : ThreadRuntimeStatus.RUNNING;
    var actual = ExecutionActivity.evaluate(f);
    assertEquals(expected, actual);
    assertEquals(
        actual == ThreadRuntimeStatus.IDLE,
        new ExecutionActivity(actual, null, List.of()).converged());
  }

  @Test
  void readsIdleAndIdentitylessInternalContinuation() {
    var f = new Fixture();
    assertEquals(ThreadRuntimeStatus.IDLE, f.read().status());
    assertNull(f.read().identity());
    var internal = new Fixture(ThreadKind.COMPACTION);
    internal.start(false);
    internal.close(true);
    assertEquals(ThreadRuntimeStatus.RUNNING, internal.read().status());
    assertNull(internal.read().identity(), "内部线程的步骤允许没有执行身份");
  }

  @Test
  void readsOpenStepAndContinuationIdentitiesBeforeQueuedInput() {
    var f = new Fixture();
    var identity = f.start(true);
    var state = mock(LockedDriverState.class);
    when(state.activity()).thenReturn(DriverActivity.ACTIVE);
    when(state.requestHeadEntryId()).thenReturn(f.start.id());
    when(state.atBasis(f.start.id())).thenReturn(true);
    f.driver.withState(state);
    assertEquals(ThreadRuntimeStatus.RUNNING, f.read().status());
    assertEquals(identity, f.read().identity());
    f.driver.withState(
        new FakeAgentDriver.FakeLockedDriverState(DriverActivity.NONE, null, null, null, null));
    f.close(true);
    f.queue();
    assertEquals(ThreadRuntimeStatus.RUNNING, f.read().status());
    assertEquals(identity, f.read().identity());
  }

  @Test
  void readsWaitingChildrenThenAppendedInputWithItsIdentity() {
    var f = new Fixture();
    var closed = f.start(true);
    f.close(false);
    f.child();
    assertEquals(ThreadRuntimeStatus.WAITING, f.read().status());
    assertEquals(closed, f.read().identity(), "最近关闭的自有步骤");
    f.exit(TestIds.id(25001L), null, ExecutionExitKind.LOCAL_EXECUTION);
    assertEquals(ThreadRuntimeStatus.WAITING, f.read().status(), "后台任务优先于退出待确认");
    var queued = f.queue();
    assertEquals(ThreadRuntimeStatus.RUNNING, f.read().status());
    assertEquals(queued, f.read().identity(), "排队消息优先于最近关闭步骤");
  }

  @Test
  void shellJobKeepsClosedExecutionAliveAndOnlyLiveUncancelledJobHasIdentity() {
    var f = new Fixture();
    var identity = f.start(true);
    f.close(false);
    Long id = TestIds.id(25002L);
    f.store.transaction(
        tx -> {
          tx.threads().lock(f.baseline.threadId()).orElseThrow();
          tx.shellJobs()
              .insert(
                  new ShellJob(
                      id,
                      f.baseline.threadId(),
                      f.start.id(),
                      EnvironmentId.of(f.baseline.threadId()),
                      "call",
                      "command",
                      "{}",
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      T1,
                      T1,
                      null,
                      null,
                      T1.plusSeconds(60)));
          return null;
        });
    assertEquals(ThreadRuntimeStatus.WAITING, f.read().status());
    assertEquals(identity, f.read().identity());
    f.exit(id, null, ExecutionExitKind.JOB);
    assertEquals(ThreadRuntimeStatus.WAITING, f.read().status());
    assertEquals(
        identity,
        f.store.transaction(
            tx -> ActiveExecutionQuery.find(tx, id, f.drivers).orElseThrow().turn()));
    f.store.transaction(
        tx -> {
          tx.threads().lock(f.baseline.threadId()).orElseThrow();
          var job = tx.shellJobs().lockForUpdate(id).orElseThrow();
          tx.shellJobs().update(job.requestCancellation(JobCancelReason.USER, T1));
          return null;
        });
    assertEquals(
        Optional.empty(), f.store.transaction(tx -> ActiveExecutionQuery.find(tx, id, f.drivers)));
    f.store.transaction(
        tx -> {
          tx.threads().lock(f.baseline.threadId()).orElseThrow();
          var job = tx.shellJobs().lockForUpdate(id).orElseThrow();
          tx.shellJobs().update(job.finish(ShellJobStatus.CANCELLED, null, T1));
          return null;
        });
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, f.read().status());
    assertEquals(
        Optional.empty(), f.store.transaction(tx -> ActiveExecutionQuery.find(tx, id, f.drivers)));
    f.store.transaction(
        tx -> {
          tx.threads().lock(f.baseline.threadId()).orElseThrow();
          tx.exits().confirm(tx.exits().find(id).orElseThrow(), ExecutionExitState.NOT_STARTED, T1);
          return null;
        });
    assertEquals(ThreadRuntimeStatus.IDLE, f.read().status());
  }

  @Test
  void stoppedChildrenAndExitArePendingAndNeverExposeIdentity() {
    var f = new Fixture();
    f.start(true);
    f.close(false);
    f.exit(TestIds.id(25003L), null, ExecutionExitKind.LOCAL_EXECUTION);
    f.stop();
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, f.read().status());
    assertNull(f.read().identity());
    var child = new Fixture();
    child.child();
    child.stop();
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, child.read().status());
  }

  @Test
  void driverAnchorSuppliesIdentityAndLiveRunAndRemoteExitsDoNotBlockWaiting() {
    var f = new Fixture();
    var identity = f.start(true);
    var runStart = f.start;
    f.close(false);
    Long run = TestIds.id(25004L);
    f.exit(run, null, ExecutionExitKind.LOCAL_EXECUTION, runStart);
    f.exit(TestIds.id(25005L), run, ExecutionExitKind.REMOTE, runStart);
    var jobs =
        List.of(
            new JobView(
                "job",
                JobKind.OTHER,
                JobStatus.RUNNING,
                "background",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                T1,
                null,
                null,
                false,
                JobSource.NATIVE));
    doReturn(Optional.of(new DriverExecution(run, runStart.id(), true, jobs)))
        .when(f.driver)
        .liveExecution(any(), any());
    assertEquals(ThreadRuntimeStatus.WAITING, f.read().status());
    assertEquals(identity, f.read().identity());
    assertEquals(jobs, f.read().jobs());
    f.queue();
    assertEquals(identity, f.read().identity(), "Driver 锚点优先于排队消息");
    doReturn(Optional.empty()).when(f.driver).liveExecution(any(), any());
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, f.read().status());
    doReturn(Optional.of(new DriverExecution(run, runStart.id(), false, List.of())))
        .when(f.driver)
        .liveExecution(any(), any());
    assertEquals(ThreadRuntimeStatus.RUNNING, f.read().status());
  }

  @Test
  void batchStatusesMatchSingleReadsIncludingNativeDriverWaiting() {
    var f = new Fixture();
    f.start(true);
    f.close(false);
    Long idleChild =
        f.store.transaction(
            tx -> {
              Long id = tx.nextId();
              var root = tx.threads().find(f.baseline.threadId()).orElseThrow();
              tx.threads()
                  .insert(
                      new ThreadState(
                          id,
                          root.sessionId(),
                          root.id(),
                          f.baseline.rootEntryId(),
                          null,
                          "idle-child",
                          root.rootThreadId(),
                          null,
                          ThreadKind.SUBAGENT,
                          null,
                          ThreadExecutionControl.RUNNABLE,
                          0,
                          1,
                          0,
                          T0,
                          T0));
              return id;
            });
    doAnswer(
            invocation -> {
              ThreadState thread = invocation.getArgument(1);
              if (thread.id().equals(f.baseline.threadId())) {
                return Optional.of(
                    new DriverExecution(TestIds.id(25006L), thread.headEntryId(), true, List.of()));
              }
              return Optional.empty();
            })
        .when(f.driver)
        .liveExecution(any(), any());

    f.store.readSnapshot(
        tx -> {
          List<ThreadState> threads =
              List.of(
                  tx.threads().find(f.baseline.threadId()).orElseThrow(),
                  tx.threads().find(idleChild).orElseThrow());
          List<ThreadRuntimeStatus> single =
              threads.stream().map(t -> ExecutionActivity.read(tx, t, f.drivers).status()).toList();
          var batch = ExecutionActivity.readStatuses(tx, threads, f.drivers);
          assertEquals(single, batch);
          assertEquals(ThreadRuntimeStatus.WAITING, batch.get(0));
          assertEquals(ThreadRuntimeStatus.IDLE, batch.get(1));
          return null;
        });
  }

  @Test
  void snapshotStatusListAndTreeShareTheSameActivity() {
    var f = new Fixture();
    var identity = f.start(true);
    f.close(false);
    f.child();
    var runtime =
        new HarnessRuntime(
            f.store, f.drivers, HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
    assertProjection(runtime, f.baseline.threadId(), ThreadRuntimeStatus.WAITING, identity);
    var append = f.queue();
    assertProjection(runtime, f.baseline.threadId(), ThreadRuntimeStatus.RUNNING, append);
    f.stop();
    assertProjection(runtime, f.baseline.threadId(), ThreadRuntimeStatus.EXIT_PENDING, null);
  }

  @Test
  void statusListAndTreeReadEachHeadOncePerSnapshot() {
    var store = new ActivityReadStore();
    var f = new Fixture(store);
    f.start(true);
    f.close(false);
    f.child();
    var runtime =
        new HarnessRuntime(store, f.drivers, HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
    var root = f.baseline.threadId();
    var nodes = store.transaction(tx -> tx.threads().listByRoot(root));
    var expected = nodes.stream().map(ThreadState::headEntryId).sorted().toList();
    store.heads.clear();
    runtime.getThreadStatuses(nodes.stream().map(ThreadState::id).toList());
    var listHeads = store.heads.stream().sorted().toList();
    store.heads.clear();
    runtime.getThreadTree(root);
    assertEquals(
        List.of(expected, expected), List.of(listHeads, store.heads.stream().sorted().toList()));
  }

  @Test
  void revocationReadsExitPendingOnceWithoutRewritingClosedTurn() {
    var store = new ActivityReadStore();
    var f = new Fixture(store);
    var identity = f.start(true);
    f.close(false);
    f.exit(TestIds.id(25007L), null, ExecutionExitKind.LOCAL_EXECUTION);
    var runtime =
        new HarnessRuntime(store, f.drivers, HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
    var root = f.baseline.threadId();
    var before = runtime.findThreadState(root).orElseThrow();
    assertEquals(ThreadRuntimeStatus.EXIT_PENDING, f.read().status());
    store.heads.clear();
    store.queues = 0;
    runtime.stopRevokedTurns(List.of(root), identity::equals, (turn, fact) -> false);
    assertEquals(List.of(1, 1), List.of(store.heads.size(), store.queues));
    assertEquals(before, runtime.findThreadState(root).orElseThrow());
    assertNotNull(
        store.transaction(tx -> tx.exits().loadUnconfirmed(root).getFirst().accessRevokedAt()));
  }

  private static void assertProjection(
      HarnessRuntime runtime, Long threadId, ThreadRuntimeStatus expected, TurnIdentity identity) {
    var snapshot = runtime.getThreadSnapshot(threadId);
    var status = runtime.getThreadStatuses(List.of(threadId)).getFirst();
    var tree =
        runtime.getThreadTree(threadId).stream()
            .filter(node -> node.thread().id().equals(threadId))
            .findFirst()
            .orElseThrow();
    assertEquals(expected, snapshot.runtimeStatus());
    assertEquals(expected, status.runtimeStatus());
    assertEquals(expected, tree.status());
    assertEquals(identity, snapshot.activeIdentity());
    assertEquals(identity, status.activeTurn());
    assertEquals(Optional.ofNullable(identity), runtime.findActiveThreadTurn(threadId));
  }

  @Test
  void resolvesQueuedChildTurnAndReplaysOnlyItsOwnBranch() {
    var f = new Fixture(ThreadKind.SUBAGENT);
    var runtime =
        new HarnessRuntime(
            f.store, f.drivers, HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
    Long child = f.baseline.threadId();
    Long root = runtime.findRootThreadId(child).orElseThrow();
    var previous = f.start(true);
    f.close(false);
    var queued = f.queue();
    assertEquals(queued, runtime.requireThreadTurnIdentity(child, queued.controlId()));
    assertEquals(previous, runtime.requireThreadTurnIdentity(child, previous.controlId()));
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () -> runtime.requireThreadTurnIdentity(root, previous.controlId()))
            .reason());
    f.store.transaction(
        tx -> {
          var thread = tx.threads().lock(root).orElseThrow();
          var sharedHead = tx.threads().find(child).orElseThrow().headEntryId();
          tx.threads().update(thread.advanceHead(sharedHead, T1));
          return null;
        });
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () -> runtime.requireThreadTurnIdentity(root, previous.controlId()))
            .reason());
  }

  @Test
  void exitPendingRejectsAppendButAcceptsStop() {
    var f = new Fixture();
    var identity = f.start(true);
    f.close(false);
    f.exit(TestIds.id(25007L), null, ExecutionExitKind.LOCAL_EXECUTION);
    var runtime =
        new HarnessRuntime(
            f.store, f.drivers, HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);
    assertEquals(
        ThreadRuntimeStatus.EXIT_PENDING,
        runtime.getThreadSnapshot(f.baseline.threadId()).runtimeStatus());
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            f.baseline.threadId(),
                            identity.actorId(),
                            TestIds.key(25008L),
                            identity.controlId(),
                            AgentMessage.user("append")),
                        AcceptancePreflight.IDENTITY))
            .reason());
    var before = runtime.findThreadState(f.baseline.threadId()).orElseThrow();
    runtime.stopTurn(
        new TurnStopCommand(
            before.id(),
            identity.actorId(),
            identity.controlId(),
            UUID.randomUUID(),
            before.version()));
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(before.id()).orElseThrow().executionControl());
  }

  private static class Fixture {
    final InMemoryHarnessStore store;
    final Baseline baseline;

    Fixture() {
      this(ThreadKind.USER);
    }

    Fixture(ThreadKind kind) {
      this(new InMemoryHarnessStore(), kind);
    }

    Fixture(ActivityReadStore store) {
      this(store, ThreadKind.USER);
    }

    Fixture(InMemoryHarnessStore store, ThreadKind kind) {
      this.store = store;
      var root = seedBaseline(store);
      baseline =
          kind == ThreadKind.USER
              ? root
              : store.transaction(
                  tx -> {
                    Long id = tx.nextId();
                    tx.threads()
                        .insert(
                            new ThreadState(
                                id,
                                root.sessionId(),
                                root.threadId(),
                                root.rootEntryId(),
                                (kind == ThreadKind.USER ? CREATION_REQUEST_HASH : null),
                                "internal",
                                root.threadId(),
                                null,
                                kind,
                                (kind == ThreadKind.COMPACTION ? 100 : null),
                                ThreadExecutionControl.RUNNABLE,
                                0,
                                1,
                                0,
                                T0,
                                T0));
                    return new Baseline(root.sessionId(), root.rootEntryId(), id);
                  });
    }

    final FakeAgentDriver driver = spy(new FakeAgentDriver(settings().execution().driver()));
    final DriverRegistry drivers = new DriverRegistry(driver);
    Entry start;

    ExecutionActivity read() {
      return store.transaction(
          tx ->
              ExecutionActivity.read(
                  tx, tx.threads().lock(baseline.threadId()).orElseThrow(), drivers));
    }

    TurnIdentity start(boolean withIdentity) {
      return store.transaction(
          tx -> {
            var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
            var identity =
                TurnControlCommands.identity(
                    tx.nextId(), thread.id(), thread.headEntryId(), settings());
            start =
                new Entry(
                    tx.nextId(),
                    thread.sessionId(),
                    thread.headEntryId(),
                    new TurnStartPayload(
                        TurnStartReason.INPUT,
                        settings(),
                        thread.id(),
                        withIdentity ? identity : null),
                    T1);
            tx.entries().insert(start);
            tx.threads().update(thread.advanceHead(start.id(), T1));
            return identity;
          });
    }

    void close(boolean continuation) {
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
            var input = userMessageEntry(tx.nextId(), thread.sessionId(), thread.headEntryId(), T1);
            tx.entries().insert(input);
            var assistant = assistantEntry(tx.nextId(), thread.sessionId(), input.id(), T1);
            tx.entries().insert(assistant);
            var end =
                new Entry(
                    tx.nextId(),
                    thread.sessionId(),
                    assistant.id(),
                    new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, continuation, null),
                    T1);
            tx.entries().insert(end);
            tx.threads().update(thread.advanceHead(end.id(), T1));
            return null;
          });
    }

    TurnIdentity queue() {
      return store.transaction(
          tx -> {
            var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
            var identity =
                TurnControlCommands.identity(
                    tx.nextId(), thread.id(), thread.headEntryId(), settings());
            tx.commands()
                .insert(
                    List.of(
                        new ThreadCommand(
                            thread.id(),
                            thread.nextCommandSequence(),
                            new UserMessageCommandPayload(
                                userMessagePayload("append").message(), identity, null, null),
                            TestIds.key(tx.nextId()),
                            CREATION_REQUEST_HASH,
                            null,
                            null,
                            null,
                            T1)));
            tx.threads().update(thread.reserveCommandSequences(1, T1));
            return identity;
          });
    }

    void child() {
      store.transaction(
          tx -> {
            Long id = tx.nextId();
            tx.threads()
                .insert(
                    new ThreadState(
                        id,
                        baseline.sessionId(),
                        baseline.threadId(),
                        baseline.rootEntryId(),
                        null,
                        "child",
                        baseline.threadId(),
                        null,
                        ThreadKind.SUBAGENT,
                        null,
                        ThreadExecutionControl.RUNNABLE,
                        0,
                        2,
                        0,
                        T0,
                        T0));
            tx.threads().lock(id);
            tx.commands()
                .insert(
                    List.of(
                        new ThreadCommand(
                            id,
                            1,
                            userMessagePayload("task"),
                            TestIds.key(tx.nextId()),
                            CREATION_REQUEST_HASH,
                            null,
                            null,
                            null,
                            T0)));
            tx.joins()
                .insert(
                    new ThreadJoin(
                        tx.nextId(),
                        baseline.threadId(),
                        id,
                        1,
                        null,
                        null,
                        null,
                        T0,
                        T0,
                        JoinDelivery.NOTIFY_PARENT,
                        "Agent task",
                        null));
            return null;
          });
    }

    void stop() {
      store.transaction(
          tx -> {
            var t = tx.threads().lock(baseline.threadId()).orElseThrow();
            tx.threads()
                .update(
                    StoreTestSupport.withReservedSequences(
                        t, 1, ThreadExecutionControl.STOPPED, T1));
            return null;
          });
    }

    void exit(Long id, Long parent, ExecutionExitKind kind) {
      exit(id, parent, kind, start);
    }

    void exit(Long id, Long parent, ExecutionExitKind kind, Entry anchor) {
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
            Long invocation = parent == null ? id : parent;
            tx.exits()
                .register(
                    ExecutionExitFixtures.fact(
                        id,
                        thread.id(),
                        anchor.id(),
                        invocation,
                        1,
                        TestIds.key(29001L),
                        kind,
                        parent,
                        EnvironmentId.of(thread.id()),
                        ExecutionExitState.UNCONFIRMED,
                        T1,
                        null,
                        null));
            return null;
          });
    }
  }
}
