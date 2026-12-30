package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.*;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.*;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionDrain;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionHandle;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionRegistration;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** The same durable execution scenarios also run against PostgreSQL. */
public abstract class ShellJobProcessorTest {
  protected static final EnvironmentId ENV = EnvironmentId.of(TestIds.id(901));
  protected HarnessStore store;
  private UUID nodeId = TestIds.key(902);

  protected UUID replacementNode() {
    return TestIds.key(25001L);
  }

  protected ScheduledExecutorService scheduler;
  protected Runnable heartbeatTick;
  protected ShellJobProcessor processor;
  protected final FakeTransport remote = new FakeTransport();
  protected final AtomicBoolean failNextAttachBody = new AtomicBoolean();
  protected volatile Runnable afterPrepareBeforeAttach = () -> {};
  private volatile boolean authorized = true;
  private Long threadId;
  protected Long jobId;

  protected abstract HarnessStore createStore();

  protected ClaimedWork claim() {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(WorkTargetType.JOB, UUID.randomUUID(), Duration.ofMinutes(5), nodeId)
                .orElseThrow());
  }

  @BeforeEach
  void setup() {
    store = createStore();
    scheduler = mock(ScheduledExecutorService.class);
    when(scheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any()))
        .thenAnswer(
            inv -> {
              heartbeatTick = inv.getArgument(0);
              return mock(ScheduledFuture.class);
            });
    processor = newProcessor();
    store.transaction(
        tx -> {
          var b = new Baseline(tx.nextId(), tx.nextId(), tx.nextId());
          threadId = b.threadId();
          tx.sessions().insert(session(b.sessionId()));
          tx.entries().insert(rootEntry(b.rootEntryId(), b.sessionId()));
          Long start = tx.nextId();
          TurnStartPayload template = (TurnStartPayload) resolvedTurnStartPayload(threadId);
          TurnIdentity identity =
              new TurnIdentity(
                  TestIds.id(25002L),
                  TurnControlCommands.ACCOUNT_ACTOR,
                  TestIds.id(999L),
                  new TurnIdentity.AgentRef(
                      template.settings().agentId(),
                      TurnControlCommands.ACCOUNT_AGENT_OWNER,
                      "builtin"),
                  new TurnIdentity.Placement(ENV.value(), TestIds.id(998L), "/tmp"),
                  List.of(),
                  1);
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      b.sessionId(),
                      b.rootEntryId(),
                      new TurnStartPayload(
                          template.reason(), template.settings(), threadId, identity),
                      T1));
          tx.threads().insert(siblingRoot(threadId, b.sessionId(), start, "shell"));
          tx.threads().lock(threadId).orElseThrow();
          jobId = tx.nextId();
          Instant now = tx.now();
          assertEquals(
              ShellJobLimits.Admission.ACCEPTED,
              StoreTestSupport.registerShellJob(
                  tx,
                  new ShellJob(
                      jobId,
                      threadId,
                      start,
                      ENV,
                      "call",
                      "Build",
                      "{\"command\":\"echo ok\",\"workdir\":\"/tmp\"}",
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      now,
                      now,
                      null,
                      null,
                      now.plusSeconds(60))));
          return null;
        });
  }

  protected ShellJobProcessor newProcessor() {
    ExecutionExitJournal journal = mock(ExecutionExitJournal.class);
    when(journal.write(any())).thenAnswer(inv -> inv.getArgument(0));
    when(journal.loadAll()).thenReturn(new ExecutionExitJournalSnapshot(List.of(), List.of()));
    var confirmer =
        new ExecutionExitConfirmer(
            store, journal, Clock.systemUTC(), () -> mock(DriverRegistry.class));
    var delegate = new ExecutionLifecycle(store, journal, confirmer);
    delegate.start();
    LocalExecutionLifecycle lifecycle =
        new LocalExecutionLifecycle() {
          @Override
          public void start() {
            delegate.start();
          }

          @Override
          public LocalExecutionHandle begin(
              ExecutionIdentity identity, LocalExecutionRegistration registration) {
            LocalExecutionHandle handle = delegate.begin(identity, registration);
            if (handle.registered()) {
              afterPrepareBeforeAttach.run();
            }
            return new LocalExecutionHandle() {
              @Override
              public boolean registered() {
                return handle.registered();
              }

              @Override
              public boolean attachBody(Thread body) {
                if (failNextAttachBody.compareAndSet(true, false)) {
                  return false;
                }
                return handle.attachBody(body);
              }

              @Override
              public void detachBody() {
                handle.detachBody();
              }

              @Override
              public void requestCancel() {
                handle.requestCancel();
              }

              @Override
              public void provenExit(ExecutionExitState state) {
                handle.provenExit(state);
              }

              @Override
              public void exitNotProven() {
                handle.exitNotProven();
              }
            };
          }

          @Override
          public LocalExecutionDrain awaitDrain(Duration timeout) {
            return delegate.awaitDrain(timeout);
          }

          @Override
          public void close() {
            delegate.close();
          }
        };
    return new ShellJobProcessor(
        store,
        remote,
        () -> new ProcessorLeaseConfig(Duration.ofMinutes(5), Duration.ofMinutes(1)),
        scheduler,
        Runnable::run,
        lifecycle,
        confirmer,
        (tx, thread, identity) -> authorized);
  }

  @AfterEach
  void cleanup() {
    processor.close();
    scheduler.shutdownNow();
  }

  protected Optional<ShellJob> storedJob() {
    return store.transaction(tx -> tx.shellJobs().find(jobId));
  }

  protected ShellJob job() {
    return storedJob().orElseThrow();
  }

  private ThreadCommand receiptCommand() {
    return store.transaction(
        tx -> {
          List<ThreadCommand> commands =
              Stream.concat(
                      tx.commands().listQueued(threadId).stream(),
                      tx.commands().loadAppliedNotificationsAfter(threadId, 0).stream())
                  .filter(
                      command ->
                          command.type() == ThreadCommandType.NOTIFICATION
                              && command.keyKind() == CommandKeyKind.JOB_RESULT
                              && CommandKeyKind.JOB_RESULT
                                  .forInvocation(jobId)
                                  .equals(command.idempotencyKey()))
                  .distinct()
                  .toList();
          assertEquals(1, commands.size(), "expected exactly one receipt command for job");
          return commands.get(0);
        });
  }

  protected JobReceipt receipt() {
    ThreadCommand command = receiptCommand();
    NotificationPayload notification =
        command.payload() instanceof NotificationCommandPayload payload
            ? payload.notification()
            : (NotificationPayload)
                store.transaction(
                    tx -> tx.entries().find(command.appliedEntryId()).orElseThrow().payload());
    assertEquals(NotificationKind.JOB_RESULT, notification.kind());
    assertEquals(jobId.toString(), notification.job().jobId());
    return notification.job();
  }

  protected ShellJob deliveredJob(ShellJobStatus status) {
    ShellJob job = job();
    assertEquals(status, job.status());
    assertEquals(Long.valueOf(receiptCommand().sequence()), job.deliveryCommandSequence());
    return job;
  }

  protected JobReceipt deletedJobReceipt(JobStatus status) {
    assertTrue(
        storedJob().isEmpty(), "job row must be deleted once exit is confirmed and delivered");
    JobReceipt receipt = receipt();
    assertEquals(status, receipt.status());
    return receipt;
  }

  protected void cancelJob() {
    store.transaction(
        tx -> {
          ThreadTreeLocks.lockForThread(tx, threadId);
          tx.threads().lock(threadId).orElseThrow();
          ShellJobs.requestCancel(tx, jobId, JobCancelReason.USER);
          return null;
        });
    processor.cancel(jobId);
  }

  @Test
  void normalCompletionAndLateExitConfirmationAreIndependent() {
    ClaimedWork claim = claim();
    Long turn = job().turnStartEntryId();
    AtomicReference<List<ExecutionExitFact>> running = new AtomicReference<>();
    remote.duringInvoke =
        () -> running.set(store.transaction(tx -> tx.exits().loadUnconfirmed(threadId)));
    assertEquals(ProcessResult.STARTED, processor.process(claim));
    assertEquals(2, running.get().size());
    ExecutionExitFact local =
        running.get().stream()
            .filter(f -> !jobId.equals(f.executionId()))
            .findFirst()
            .orElseThrow();
    ExecutionExitFact task =
        running.get().stream().filter(f -> jobId.equals(f.executionId())).findFirst().orElseThrow();
    assertEquals(
        new ExecutionIdentity(
            local.executionId(),
            threadId,
            turn,
            jobId,
            1,
            claim.leaseToken(),
            ExecutionExitKind.TOOL,
            null,
            null,
            null),
        local.identity());
    assertEquals(
        new ExecutionIdentity(
            jobId,
            threadId,
            turn,
            jobId,
            1,
            claim.leaseToken(),
            ExecutionExitKind.JOB,
            null,
            ENV,
            "process.exec"),
        task.identity());
    assertEquals(
        ExecutionExitState.STUDIO_EXITED,
        store.transaction(tx -> tx.exits().find(local.executionId()).orElseThrow().state()));
    remote.result(0, "EXITED");
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(deliveredJob(ShellJobStatus.SUCCEEDED).result().contains("exitCode"));
    assertEquals(JobStatus.COMPLETED, receipt().status());
    remote.listener.onExitConfirmed();
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(storedJob().isEmpty());
    assertEquals(JobStatus.COMPLETED, receipt().status());
  }

  @Test
  void nonzeroExitFailsAndEarlyExitConfirmationDoesNotFinishJob() {
    processor.process(claim());
    remote.listener.onExitConfirmed();
    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.result(7, "EXITED");
    assertEquals("The command exited with code 7.", deletedJobReceipt(JobStatus.FAILED).error());
  }

  @Test
  void daemonTimeoutIsTimedOut() {
    processor.process(claim());
    remote.result(0, "TIMED_OUT");
    deliveredJob(ShellJobStatus.TIMED_OUT);
  }

  @Test
  void cancellationBeforeStartNeverInvokes() {
    cancelJob();
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.CANCELLED).error());
    assertEquals(0, remote.invokes);
  }

  @Test
  void runningCancellationWaitsForActualTerminalAndKeepsOutput() {
    processor.process(claim());
    cancelJob();
    assertTrue(remote.handle.cancelled);
    assertFalse(remote.handle.terminated);
    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.result(0, "EXITED");
    ShellJob finished = deliveredJob(ShellJobStatus.CANCELLED);
    assertEquals(JobCancelReason.USER, finished.cancelReason());
    assertTrue(finished.result().contains("exitCode"));
    assertEquals(JobStatus.CANCELLED, receipt().status());
  }

  @Test
  void uncertainSendOnlyAttachesAfterHandover() {
    remote.startFailure = new EnvironmentCapabilitySendUncertainException("uncertain");
    processor.process(claim());
    processor.close();
    processor = newProcessor();
    releaseDelay();
    processor.process(claim());
    assertEquals(1, remote.invokes);
    assertEquals(1, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  protected void releaseDelay() {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(new WorkTarget(WorkTargetType.JOB, jobId), ENV);
          return null;
        });
  }

  @Test
  void closeHandsOverWithoutCancellingRemote() {
    processor.process(claim());
    FakeHandle original = remote.handle;
    processor.close();
    assertFalse(original.cancelled);
    assertFalse(original.terminated);
    processor = newProcessor();
    processor.process(claim());
    assertEquals(1, remote.invokes);
    assertEquals(1, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void closeInterruptsASendThatIsStillRunning() throws Exception {
    var sending = new CountDownLatch(1);
    remote.duringInvoke =
        () -> {
          sending.countDown();
          try {
            new CountDownLatch(1).await();
          } catch (InterruptedException interrupted) {
            throw new EnvironmentCapabilitySendUncertainException("interrupted while sending");
          }
        };
    ClaimedWork claim = claim();
    var processing = new FutureTask<>(() -> processor.process(claim));
    Thread.startVirtualThread(processing);
    assertTrue(sending.await(5, TimeUnit.SECONDS));
    processor.close();
    assertEquals(ProcessResult.LOST_OWNERSHIP, processing.get(5, TimeUnit.SECONDS));
    assertEquals(ShellJobStatus.RUNNING, job().status());
  }

  @Test
  void completionDuringSendDoesNotInterruptTheSender() {
    var interrupted = new AtomicBoolean();
    remote.duringInvoke =
        () -> {
          var delivery = Thread.startVirtualThread(() -> remote.result(0, "EXITED"));
          try {
            delivery.join();
          } catch (InterruptedException error) {
            interrupted.set(true);
          }
          interrupted.compareAndSet(false, Thread.currentThread().isInterrupted());
        };
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    assertFalse(interrupted.get());
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void cancellationSurvivesNodeHandoverWithoutStartingAgain() {
    processor.process(claim());
    var original = remote.handle;
    processor.close();
    cancelJob();
    assertFalse(original.cancelled);
    nodeId = replacementNode();
    processor = newProcessor();
    processor.process(claim());
    assertEquals(1, remote.invokes);
    assertEquals(1, remote.attaches);
    assertTrue(remote.handle.cancelled);
    remote.result(137, "EXITED");
    deliveredJob(ShellJobStatus.CANCELLED);
  }

  @Test
  void recoverNotFoundIsUnknownAndDoesNotReplay() {
    processor.process(claim());
    processor.close();
    processor = newProcessor();
    processor.process(claim());
    remote.listener.onError(new EnvironmentCapabilitySendUncertainException("not found"));
    deliveredJob(ShellJobStatus.UNKNOWN);
    assertEquals(1, remote.invokes);
  }

  @Test
  void busyIsFailedAndDefinitelyNotStarted() {
    remote.startFailure = new EnvironmentCapabilityBusyException("capacity full");
    processor.process(claim());
    assertTrue(deletedJobReceipt(JobStatus.FAILED).error().contains("capacity full"));
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void authorizationFailureCancelsWithoutSending() {
    authorized = false;
    processor.process(claim());
    deletedJobReceipt(JobStatus.CANCELLED);
    assertEquals(0, remote.invokes);
  }

  @Test
  void duplicateDeliveryDoesNotStartTwice() {
    ClaimedWork claim = claim();
    processor.process(claim);
    assertEquals(ProcessResult.LOST_OWNERSHIP, processor.process(claim));
    remote.result(0, "EXITED");
    remote.result(0, "EXITED");
    assertEquals(1, remote.invokes);
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void unavailableBeforeSendReturnsReadyAndLaterInvokesOnceAccepted() {
    remote.startFailure = new EnvironmentCapabilityUnavailableException("offline");
    assertEquals(ProcessResult.RESCHEDULED, processor.process(claim()));
    Instant deadline = job().deadlineAt();
    assertEquals(ShellJobStatus.READY, job().status());
    assertNull(job().startedAt());
    remote.startFailure = null;
    releaseDelay();
    processor.process(claim());
    assertEquals(deadline, job().deadlineAt());
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void remoteFailurePreservesErrorText() {
    processor.process(claim());
    remote.listener.onError(new EnvironmentCapabilityFailedException("daemon capacity full"));
    assertTrue(deliveredJob(ShellJobStatus.FAILED).result().contains("daemon capacity full"));
    assertTrue(receipt().error().contains("daemon capacity full"));
  }

  @Test
  void authorityIsRecheckedWhileRunning() {
    processor.process(claim());
    authorized = false;
    processor.cancel(jobId);
    assertEquals(JobCancelReason.ACCESS_REVOKED, job().cancelReason());
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertTrue(remote.handle.cancelled);
    remote.result(0, "EXITED");
    assertEquals(
        JobCancelReason.ACCESS_REVOKED, deliveredJob(ShellJobStatus.CANCELLED).cancelReason());
  }

  @Test
  void cancelledAndCompletedConcurrentlyHaveOneTerminalCommit() throws Exception {
    processor.process(claim());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      var cancel =
          workers.submit(
              () -> {
                start.await();
                cancelJob();
                return null;
              });
      var complete =
          workers.submit(
              () -> {
                start.await();
                remote.result(0, "EXITED");
                return null;
              });
      start.countDown();
      cancel.get(10, TimeUnit.SECONDS);
      complete.get(10, TimeUnit.SECONDS);
    }
    ShellJob finished = job();
    assertTrue(
        finished.status() == ShellJobStatus.SUCCEEDED
            || finished.status() == ShellJobStatus.CANCELLED);
    assertEquals(Long.valueOf(receiptCommand().sequence()), finished.deliveryCommandSequence());
    assertEquals(
        finished.status() == ShellJobStatus.SUCCEEDED ? JobStatus.COMPLETED : JobStatus.CANCELLED,
        receipt().status());
  }

  @Test
  void readyDeadlineHasAlreadyExpiredNeverInvokes() {
    ShellJob previous = job();
    cancelJob();
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          jobId = tx.nextId();
          Instant now = tx.now();
          StoreTestSupport.registerShellJob(
              tx,
              new ShellJob(
                  jobId,
                  threadId,
                  previous.turnStartEntryId(),
                  ENV,
                  "expired",
                  "Expired",
                  previous.request(),
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  now.minusSeconds(120),
                  now,
                  null,
                  null,
                  now.minusSeconds(1)));
          return null;
        });
    processor.process(claim());
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.TIMED_OUT).error());
    assertEquals(0, remote.invokes);
  }

  @Test
  void heartbeatReadsCancellationWithoutAccelerationAndResendsCancel() {
    processor.process(claim());
    store.transaction(
        tx -> {
          ThreadTreeLocks.lockForThread(tx, threadId);
          tx.threads().lock(threadId).orElseThrow();
          ShellJobs.requestCancel(tx, jobId, JobCancelReason.MODEL);
          return null;
        });
    assertFalse(remote.handle.cancelled);
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    remote.handle.cancelled = false;
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.CANCELLED);
  }

  @Test
  void revokedAuthorityIsCheckedByHeartbeat() {
    processor.process(claim());
    authorized = false;
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    assertEquals(JobCancelReason.ACCESS_REVOKED, job().cancelReason());
    remote.listener.onError(new EnvironmentCapabilityCancelledException("cancelled"));
    assertEquals(
        JobCancelReason.ACCESS_REVOKED, deliveredJob(ShellJobStatus.CANCELLED).cancelReason());
  }

  @Test
  void oldNodeCannotOverwriteNewNodesResult() {
    processor.process(claim());
    EnvironmentCapabilityExecutionListener old = remote.listener;
    processor.close();
    processor = newProcessor();
    processor.process(claim());
    old.onComplete(new EnvironmentCapabilityResult("call", List.of(), true, "{}"));
    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void attachingWhileOfflineKeepsRunning() {
    processor.process(claim());
    processor.close();
    processor = newProcessor();
    remote.attachFailure = new EnvironmentCapabilityUnavailableException("offline");
    assertEquals(ProcessResult.RESCHEDULED, processor.process(claim()));
    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.attachFailure = null;
    releaseDelay();
    processor.process(claim());
    remote.result(0, "EXITED");
    assertEquals(1, remote.invokes);
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void oversizedResultIsRejectedAndTerminalRedeliveryDoesNotDeliverTwice() {
    processor.process(claim());
    remote.listener.onComplete(
        new EnvironmentCapabilityResult(
            "call", List.of(new TextResultContent("x".repeat(1024 * 1024))), false, "{}"));
    deliveredJob(ShellJobStatus.FAILED);
    releaseDelay();
    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals(JobStatus.FAILED, receipt().status());
  }

  @Test
  void exitReconcilerSkipsRunningJobButRecoversTerminalJob() {
    processor.process(claim());
    ExecutionExitJournal journal = mock(ExecutionExitJournal.class);
    when(journal.write(any())).thenAnswer(inv -> inv.getArgument(0));
    var confirmer =
        new ExecutionExitConfirmer(
            store, journal, Clock.systemUTC(), () -> mock(DriverRegistry.class));
    var reconciler =
        new RemoteExitReconciler(
            store,
            remote,
            confirmer,
            Runnable::run,
            mock(RemoteExitReconciler.EnvironmentOperations.class));
    reconciler.onEnvironmentReady(ENV);
    assertEquals(0, remote.attaches);
    remote.result(0, "EXITED");
    reconciler.onEnvironmentReady(ENV);
    assertEquals(1, remote.attaches);
    deliveredJob(ShellJobStatus.SUCCEEDED);
    remote.listener.onExitConfirmed();
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(storedJob().isEmpty());
    assertEquals(JobStatus.COMPLETED, receipt().status());
  }

  @Test
  void definitelyUnsentReadyCancellationConfirmsNotStartedAndDeletesWork() {
    remote.startFailure = new EnvironmentCapabilityUnavailableException("offline");
    processor.process(claim());
    assertEquals(ShellJobStatus.READY, job().status());
    cancelJob();
    deletedJobReceipt(JobStatus.CANCELLED);
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void heartbeatRejectionBeforeSendKeepsJobReadyAndLaterInvokesOnce() {
    doThrow(new RejectedExecutionException("scheduler busy"))
        .doAnswer(
            inv -> {
              heartbeatTick = inv.getArgument(0);
              return mock(ScheduledFuture.class);
            })
        .when(scheduler)
        .scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());

    processor.process(claim());
    assertEquals(0, remote.invokes);
    assertEquals(0, remote.attaches);
    assertEquals(ShellJobStatus.READY, job().status());
    assertNull(job().startedAt());

    releaseDelay();
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    assertEquals(1, remote.invokes);
    assertEquals(0, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void attachBodyFailureAfterPrepareRestoresReadyAndLaterInvokesOnce() {
    failNextAttachBody.set(true);
    assertEquals(ProcessResult.RESCHEDULED, processor.process(claim()));
    assertEquals(0, remote.invokes);
    assertEquals(0, remote.attaches);
    assertEquals(ShellJobStatus.READY, job().status());
    assertNull(job().startedAt());

    releaseDelay();
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    assertEquals(1, remote.invokes);
    assertEquals(0, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void attachBodyFailureOnReattachNeverResetsToReadyOrFabricatesNotStarted() {
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    processor.close();
    processor = newProcessor();
    failNextAttachBody.set(true);

    processor.process(claim());
    assertEquals(1, remote.invokes);
    assertEquals(0, remote.attaches);
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void handoverBetweenPrepareAndSendRestoresReadyForImmediateReclaim() throws Exception {
    var prepared = new CountDownLatch(1);
    var closeTriggered = new CountDownLatch(1);
    var closeTask = new AtomicReference<FutureTask<Void>>();
    afterPrepareBeforeAttach =
        () -> {
          prepared.countDown();
          try {
            assertTrue(closeTriggered.await(5, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        };

    ClaimedWork firstClaim = claim();
    var processing = new FutureTask<>(() -> processor.process(firstClaim));
    Thread.startVirtualThread(processing);
    assertTrue(prepared.await(5, TimeUnit.SECONDS));

    var closing =
        new FutureTask<Void>(
            () -> {
              processor.close();
              return null;
            });
    closeTask.set(closing);
    Thread closeThread = Thread.ofPlatform().name("test-shell-job-close").start(closing);
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (closeThread.getState() != Thread.State.WAITING
        && closeThread.getState() != Thread.State.TERMINATED
        && System.nanoTime() < deadlineNanos) {
      Thread.yield();
    }
    assertTrue(
        closeThread.getState() == Thread.State.WAITING
            || closeThread.getState() == Thread.State.TERMINATED,
        "close() did not reach prepare barrier");
    closeTriggered.countDown();

    closing.get(5, TimeUnit.SECONDS);
    assertEquals(ProcessResult.LOST_OWNERSHIP, processing.get(5, TimeUnit.SECONDS));
    assertEquals(0, remote.invokes);
    assertEquals(ShellJobStatus.READY, job().status());
    assertNull(job().startedAt());

    afterPrepareBeforeAttach = () -> {};
    processor = newProcessor();
    // 停机移交必须立即释放 claim（无 5s 重排延迟），新节点应直接首次发送。
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    assertEquals(1, remote.invokes);
    assertEquals(0, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  @Test
  void unavailableDuringSendAfterCancellationConfirmsNotStartedImmediately() {
    remote.duringInvoke =
        () -> {
          cancelJob();
          throw new EnvironmentCapabilityUnavailableException("offline");
        };
    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals("The command did not start.", deletedJobReceipt(JobStatus.CANCELLED).error());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void unavailableAfterCompletionDuringSendDoesNotOverwriteResult() {
    remote.duringInvoke =
        () -> {
          var delivery = Thread.startVirtualThread(() -> remote.result(0, "EXITED"));
          try {
            delivery.join();
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          }
          throw new EnvironmentCapabilityUnavailableException("late disconnect");
        };
    processor.process(claim());
    deliveredJob(ShellJobStatus.SUCCEEDED);
    assertEquals(JobStatus.COMPLETED, receipt().status());
  }

  @Test
  void lostClaimOnOldWorkerCannotDeferOrOverwriteNewClaim() {
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    EnvironmentCapabilityExecutionListener oldListener = remote.listener;
    processor.close();
    processor = newProcessor();
    assertEquals(ProcessResult.STARTED, processor.process(claim()));

    oldListener.onError(new EnvironmentCapabilityUnavailableException("stale offline"));
    oldListener.onError(new EnvironmentCapabilitySendUncertainException("stale uncertain"));
    oldListener.onComplete(new EnvironmentCapabilityResult("call", List.of(), true, "{}"));

    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
    assertEquals(JobStatus.COMPLETED, receipt().status());
  }

  @Test
  void handoverDuringSendDoesNotRescheduleAndAllowsImmediateAttach() throws Exception {
    var sending = new CountDownLatch(1);
    remote.duringInvoke =
        () -> {
          sending.countDown();
          try {
            new CountDownLatch(1).await();
          } catch (InterruptedException interrupted) {
            throw new EnvironmentCapabilitySendUncertainException("interrupted while sending");
          }
        };
    ClaimedWork firstClaim = claim();
    var processing = new FutureTask<>(() -> processor.process(firstClaim));
    Thread.startVirtualThread(processing);
    assertTrue(sending.await(5, TimeUnit.SECONDS));

    processor.close();
    assertEquals(ProcessResult.LOST_OWNERSHIP, processing.get(5, TimeUnit.SECONDS));
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));

    remote.duringInvoke = () -> {};
    processor = newProcessor();
    // 若旧 worker 的 defer(false) 竞态调用了 reschedule(5s)，这里直接 claim() 将无法立即认领。
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    assertEquals(1, remote.invokes);
    assertEquals(1, remote.attaches);
    remote.result(0, "EXITED");
    deliveredJob(ShellJobStatus.SUCCEEDED);
  }

  protected static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
    boolean cancelled;
    boolean terminated;

    public void cancel() {
      cancelled = true;
    }

    public boolean isCancelled() {
      return cancelled;
    }

    public void terminate(EnvironmentCapabilityTerminationCause cause) {
      terminated = true;
      cancelled = true;
    }

    public Duration terminalDeliveryGrace() {
      return Duration.ofSeconds(1);
    }
  }

  protected static final class FakeTransport implements EnvironmentCapabilityTransport {
    int invokes;
    int attaches;
    RuntimeException startFailure;
    RuntimeException attachFailure;
    EnvironmentCapabilityExecutionListener listener;
    FakeHandle handle;
    Runnable duringInvoke = () -> {};

    public EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId env,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      invokes++;
      if (startFailure != null) {
        throw startFailure;
      }
      this.listener = listener;
      handle = new FakeHandle();
      duringInvoke.run();
      return handle;
    }

    public EnvironmentCapabilityExecutionHandle attach(
        EnvironmentId env,
        Long id,
        String capability,
        EnvironmentCapabilityExecutionListener listener) {
      attaches++;
      if (attachFailure != null) {
        throw attachFailure;
      }
      this.listener = listener;
      return handle = new FakeHandle();
    }

    void result(int code, String outcome) {
      if (!handle.terminated) {
        listener.onComplete(
            new EnvironmentCapabilityResult(
                "call",
                List.of(),
                code != 0,
                "{\"process\":{\"outcome\":\"" + outcome + "\",\"exitCode\":" + code + "}}"));
      }
    }
  }
}
