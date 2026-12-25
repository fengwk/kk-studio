package fun.fengwk.kkstudio.harness.runtime.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.*;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.*;
import fun.fengwk.kkstudio.harness.runtime.ShellJobDelivery;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.*;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** The same durable execution scenarios also run against PostgreSQL. */
public class ShellJobProcessorTest {
  protected static final EnvironmentId ENV = EnvironmentId.of(new UUID(0, 901));
  protected HarnessStore store;
  private UUID nodeId = new UUID(0, 902);

  protected UUID replacementNode() {
    return UUID.randomUUID();
  }

  private ScheduledExecutorService scheduler;
  private Runnable heartbeatTick;
  private ShellJobProcessor processor;
  private final FakeTransport remote = new FakeTransport();
  private final AtomicInteger delivered = new AtomicInteger();
  private volatile boolean authorized = true;
  private UUID threadId;
  private UUID jobId;
  private final ShellJobs jobs = new ShellJobs((tx, thread, job) -> delivered.incrementAndGet());

  protected HarnessStore createStore() {
    return new InMemoryHarnessStore((node, env, now) -> true);
  }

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
          UUID start = tx.nextId();
          TurnStartPayload template = (TurnStartPayload) resolvedTurnStartPayload(threadId);
          TurnIdentity identity =
              new TurnIdentity(
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  new UUID(0L, 999L),
                  new TurnIdentity.AgentRef(
                      template.settings().agentId(), UUID.randomUUID(), "builtin"),
                  new TurnIdentity.Placement(ENV.value(), new UUID(0L, 998L), "/tmp"),
                  List.of(),
                  b.rootEntryId(),
                  1);
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      b.sessionId(),
                      b.rootEntryId(),
                      new TurnStartPayload(
                          template.reason(), template.settings(), threadId, null, identity),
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

  private ShellJobProcessor newProcessor() {
    ExecutionExitJournal journal = mock(ExecutionExitJournal.class);
    when(journal.write(any())).thenAnswer(inv -> inv.getArgument(0));
    when(journal.loadAll()).thenReturn(new ExecutionExitJournalSnapshot(List.of(), List.of()));
    var confirmer =
        new ExecutionExitConfirmer(
            store, journal, Clock.systemUTC(), () -> mock(DriverRegistry.class));
    var lifecycle = new ExecutionLifecycle(store, journal, confirmer);
    lifecycle.start();
    return new ShellJobProcessor(
        store,
        remote,
        () -> new ProcessorLeaseConfig(Duration.ofMinutes(5), Duration.ofMinutes(1)),
        scheduler,
        Runnable::run,
        lifecycle,
        confirmer,
        (tx, thread, identity) -> authorized,
        jobs);
  }

  @AfterEach
  void cleanup() {
    processor.close();
    scheduler.shutdownNow();
  }

  private ShellJob job() {
    return store.transaction(tx -> tx.shellJobs().find(jobId).orElseThrow());
  }

  private void cancelJob() {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          jobs.requestCancel(tx, jobId, ShellJobCancelReason.USER);
          return null;
        });
    processor.cancel(jobId);
  }

  @Test
  void normalCompletionAndLateExitConfirmationAreIndependent() {
    assertEquals(ProcessResult.STARTED, processor.process(claim()));
    remote.result(0, "EXITED");
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
    assertNull(job().deliveryCommandSequence());
    assertTrue(job().result().contains("exitCode"));
    assertEquals(1, delivered.get());
    remote.listener.onExitConfirmed();
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void nonzeroExitFailsAndEarlyExitConfirmationDoesNotFinishJob() {
    processor.process(claim());
    remote.listener.onExitConfirmed();
    assertEquals(ShellJobStatus.RUNNING, job().status());
    remote.result(7, "EXITED");
    assertEquals(ShellJobStatus.FAILED, job().status());
  }

  @Test
  void daemonTimeoutIsTimedOut() {
    processor.process(claim());
    remote.result(0, "TIMED_OUT");
    assertEquals(ShellJobStatus.TIMED_OUT, job().status());
  }

  @Test
  void cancellationBeforeStartNeverInvokes() {
    cancelJob();
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
    assertEquals(1, delivered.get());
    assertEquals(ShellJobStatus.CANCELLED, job().status());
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
    assertEquals(ShellJobStatus.CANCELLED, job().status());
    assertTrue(job().result().contains("exitCode"));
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
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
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
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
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
    assertEquals(ProcessResult.RESCHEDULED, processing.get(5, TimeUnit.SECONDS));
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
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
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
    assertEquals(ShellJobStatus.CANCELLED, job().status());
    assertEquals(1, delivered.get());
  }

  @Test
  void recoverNotFoundIsUnknownAndDoesNotReplay() {
    processor.process(claim());
    processor.close();
    processor = newProcessor();
    processor.process(claim());
    remote.listener.onError(new EnvironmentCapabilitySendUncertainException("not found"));
    assertEquals(ShellJobStatus.UNKNOWN, job().status());
    assertEquals(1, remote.invokes);
  }

  @Test
  void busyIsFailedAndDefinitelyNotStarted() {
    remote.startFailure = new EnvironmentCapabilityBusyException("capacity full");
    processor.process(claim());
    assertEquals(ShellJobStatus.FAILED, job().status());
    assertTrue(job().result().contains("capacity full"));
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void authorizationFailureCancelsWithoutSending() {
    authorized = false;
    processor.process(claim());
    assertEquals(ShellJobStatus.CANCELLED, job().status());
    assertEquals(ShellJobCancelReason.ACCESS_REVOKED, job().cancelReason());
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
    assertEquals(1, delivered.get());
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
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
  }

  @Test
  void remoteFailurePreservesErrorText() {
    processor.process(claim());
    remote.listener.onError(new EnvironmentCapabilityFailedException("daemon capacity full"));
    assertEquals(ShellJobStatus.FAILED, job().status());
    assertTrue(job().result().contains("daemon capacity full"));
  }

  @Test
  void authorityIsRecheckedWhileRunning() {
    processor.process(claim());
    authorized = false;
    processor.cancel(jobId);
    assertEquals(ShellJobCancelReason.ACCESS_REVOKED, job().cancelReason());
    assertEquals(ShellJobStatus.RUNNING, job().status());
    assertTrue(remote.handle.cancelled);
    remote.result(0, "EXITED");
    assertEquals(ShellJobStatus.CANCELLED, job().status());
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
    assertTrue(
        job().status() == ShellJobStatus.SUCCEEDED || job().status() == ShellJobStatus.CANCELLED);
    assertEquals(1, delivered.get());
  }

  @Test
  void readyDeadlineHasAlreadyExpiredNeverInvokes() {
    cancelJob();
    ShellJob previous = job();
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
    assertEquals(ShellJobStatus.TIMED_OUT, job().status());
    assertEquals(0, remote.invokes);
  }

  @Test
  void heartbeatReadsCancellationWithoutAccelerationAndResendsCancel() {
    processor.process(claim());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          jobs.requestCancel(tx, jobId, ShellJobCancelReason.MODEL);
          return null;
        });
    assertFalse(remote.handle.cancelled);
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    remote.handle.cancelled = false;
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    remote.result(0, "EXITED");
    assertEquals(ShellJobStatus.CANCELLED, job().status());
  }

  @Test
  void expiredRunningCancellationIsUnknownWithoutFabricatingExit() {
    Assumptions.assumeTrue(store instanceof InMemoryHarnessStore);
    processor.process(claim());
    cancelJob();
    ((InMemoryHarnessStore) store).setNow(job().deadlineAt().plus(ShellJobProcessor.EXIT_GRACE));
    heartbeatTick.run();
    assertTrue(remote.handle.terminated);
    assertEquals(ShellJobStatus.UNKNOWN, job().status());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @Test
  void revokedAuthorityIsCheckedByHeartbeat() {
    processor.process(claim());
    authorized = false;
    heartbeatTick.run();
    assertTrue(remote.handle.cancelled);
    assertEquals(ShellJobCancelReason.ACCESS_REVOKED, job().cancelReason());
    remote.listener.onError(new EnvironmentCapabilityCancelledException("cancelled"));
    assertEquals(ShellJobStatus.CANCELLED, job().status());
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
    assertEquals(1, delivered.get());
    assertEquals(ShellJobStatus.SUCCEEDED, job().status());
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
  }

  @Test
  void oversizedResultIsRejectedAndTerminalRedeliveryDoesNotDeliverTwice() {
    processor.process(claim());
    remote.listener.onComplete(
        new EnvironmentCapabilityResult(
            "call", List.of(new TextResultContent("x".repeat(1024 * 1024))), false, "{}"));
    assertEquals(ShellJobStatus.FAILED, job().status());
    releaseDelay();
    assertEquals(ProcessResult.TERMINATED, processor.process(claim()));
    assertEquals(1, delivered.get());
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
    remote.listener.onExitConfirmed();
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertEquals(1, delivered.get());
  }

  @Test
  void offlineReadySweepExpiresWithoutClaim() {
    Assumptions.assumeTrue(store instanceof InMemoryHarnessStore);
    ((InMemoryHarnessStore) store).setNow(job().deadlineAt().plusSeconds(120));
    var sweep = new ShellJobSweep(store, jobs);
    sweep.sweep();
    sweep.sweep();
    assertEquals(ShellJobStatus.TIMED_OUT, job().status());
    assertEquals(1, delivered.get());
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  @Test
  void runningSweepSkipsLeaseThenExpiresWithoutRemoteExitProof() {
    Assumptions.assumeTrue(store instanceof InMemoryHarnessStore);
    processor.process(claim());
    var sweep = new ShellJobSweep(store, jobs);
    ((InMemoryHarnessStore) store).setNow(job().deadlineAt().plusSeconds(120));
    sweep.sweep();
    assertEquals(ShellJobStatus.RUNNING, job().status());
    processor.close();
    sweep.sweep();
    remote.result(0, "EXITED");
    assertEquals(ShellJobStatus.UNKNOWN, job().status());
    assertEquals(1, delivered.get());
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void sweptReceiptOnlyClaimsNotStartedWhenNothingRan(boolean started) {
    Assumptions.assumeTrue(store instanceof InMemoryHarnessStore);
    if (started) {
      processor.process(claim());
      processor.close();
    }
    ((InMemoryHarnessStore) store).setNow(job().deadlineAt().plusSeconds(120));
    new ShellJobSweep(store, new ShellJobs(new ShellJobDelivery())).sweep();
    var receipt =
        store.transaction(
            tx ->
                ((NotificationCommandPayload)
                        tx.commands().findByIdempotencyKey(threadId, jobId).orElseThrow().payload())
                    .notification()
                    .job());
    assertEquals(started ? JobStatus.UNKNOWN : JobStatus.TIMED_OUT, receipt.status());
    assertEquals(
        started ? "The command started, but its outcome is unknown." : "The command did not start.",
        receipt.error());
  }

  @Test
  void definitelyUnsentReadyCancellationConfirmsNotStartedAndDeletesWork() {
    remote.startFailure = new EnvironmentCapabilityUnavailableException("offline");
    processor.process(claim());
    assertEquals(ShellJobStatus.READY, job().status());
    cancelJob();
    assertEquals(ShellJobStatus.CANCELLED, job().status());
    assertEquals(1, delivered.get());
    assertEquals(
        ExecutionExitState.NOT_STARTED,
        store.transaction(tx -> tx.exits().find(jobId).orElseThrow().state()));
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, jobId)).isEmpty()));
  }

  private static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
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

  private static final class FakeTransport implements EnvironmentCapabilityTransport {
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
        UUID id,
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
