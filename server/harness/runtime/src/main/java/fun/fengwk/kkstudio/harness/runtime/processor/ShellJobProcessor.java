package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionHandle;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.store.ClaimAdmissionGuard;
import fun.fengwk.kkstudio.harness.spi.store.ClaimedExecutionSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkHeartbeat;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolResultSanitizer;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Durable background process.exec worker. Remote execution identity survives every claim. */
public final class ShellJobProcessor implements AutoCloseable {
  public static final Duration EXIT_GRACE = Duration.ofMinutes(1);
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_RESULT_BYTES = 1024 * 1024;

  private final LocalExecutionLifecycle lifecycle;
  private final HarnessStore store;
  private final EnvironmentCapabilityTransport transport;
  private final Supplier<ProcessorLeaseConfig> leases;
  private final ScheduledExecutorService scheduler;
  private final Executor heartbeatWorker;
  private final ExecutionExitConfirmer confirmer;

  @FunctionalInterface
  public interface Eligibility {
    boolean test(HarnessStore.Transaction tx, ThreadState thread, TurnIdentity identity);
  }

  private final Eligibility eligible;
  private final ClaimedExecutionSupport<Execution> executions;

  public ShellJobProcessor(
      HarnessStore store,
      EnvironmentCapabilityTransport transport,
      Supplier<ProcessorLeaseConfig> leases,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      LocalExecutionLifecycle lifecycle,
      ExecutionExitConfirmer confirmer,
      Eligibility eligible) {
    this.store = Objects.requireNonNull(store);
    this.transport = Objects.requireNonNull(transport);
    this.leases = Objects.requireNonNull(leases);
    this.lifecycle = Objects.requireNonNull(lifecycle);
    this.scheduler = Objects.requireNonNull(scheduler);
    this.heartbeatWorker = Objects.requireNonNull(heartbeatWorker);
    this.confirmer = Objects.requireNonNull(confirmer);
    this.eligible = Objects.requireNonNull(eligible);
    executions = new ClaimedExecutionSupport<>(store, WorkTargetType.JOB);
  }

  public ProcessResult process(ClaimedWork claim) {
    var ticket = executions.admit(claim);
    if (ticket == null) {
      return ProcessResult.LOST_OWNERSHIP;
    }
    try (ticket) {
      ProcessorLeaseConfig config = leases.get();
      Execution execution = new Execution(claim, config);
      if (!ticket.attach(execution)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      if (!execution.heartbeat.start(claim)) {
        ProcessResult result = execution.rescheduleBeforePrepare(ticket);
        execution.abandon();
        return result;
      }
      if (execution.isAbandoned() || ticket.isSuperseded()) {
        execution.abandon();
        return ProcessResult.LOST_OWNERSHIP;
      }
      ShellJob snapshot =
          store.transaction(tx -> tx.shellJobs().find(claim.target().id()).orElse(null));
      if (snapshot == null) {
        execution.abandon();
        return ProcessResult.LOST_OWNERSHIP;
      }
      if (!execution.beginPrepare(ticket)) {
        execution.abandon();
        return ProcessResult.LOST_OWNERSHIP;
      }
      boolean prepareSettled = false;
      try {
        Long localId = store.nextId();
        var local =
            lifecycle.begin(
                new ExecutionIdentity(
                    localId,
                    snapshot.threadId(),
                    snapshot.turnStartEntryId(),
                    snapshot.id(),
                    1,
                    claim.leaseToken(),
                    ExecutionExitKind.TOOL,
                    null,
                    null,
                    null),
                () ->
                    store.transaction(
                        tx -> {
                          if (execution.isAbandoned() || ticket.isSuperseded()) {
                            return null;
                          }
                          execution.prepared = prepare(tx, claim, config);
                          if (execution.prepared == null
                              || execution.prepared.job().status().terminal()) {
                            return null;
                          }
                          return ExecutionExitLedger.register(
                              tx,
                              localId,
                              snapshot.threadId(),
                              snapshot.id(),
                              1,
                              claim.leaseToken(),
                              ExecutionExitKind.TOOL,
                              null,
                              null,
                              snapshot.turnStartEntryId());
                        }));
        if (!local.registered()) {
          ProcessResult result;
          if (execution.prepared != null && execution.prepared.launch()) {
            result = execution.revertUnsentBeforeDispatch(ticket);
          } else {
            result =
                execution.prepared != null && execution.prepared.job().status().terminal()
                    ? ProcessResult.TERMINATED
                    : ProcessResult.LOST_OWNERSHIP;
          }
          execution.finishPrepare();
          prepareSettled = true;
          local.provenExit(ExecutionExitState.NOT_STARTED);
          execution.abandon();
          return result;
        }
        execution.bindLocal(local);
        boolean entered = false;
        try {
          EnvironmentCapabilityExecutionRequest request =
              execution.prepared.launch() ? buildRequest(execution.prepared) : null;
          if (!execution.tryEnterDispatch(local, ticket)) {
            ProcessResult result =
                execution.prepared.launch()
                    ? execution.revertUnsentBeforeDispatch(ticket)
                    : execution.deferAttachAbortedBeforeDispatch(ticket);
            execution.finishPrepare();
            prepareSettled = true;
            execution.abandon();
            return result;
          }
          prepareSettled = true;
          entered = true;
          return execution.send(request);
        } finally {
          local.detachBody();
          // 确认退出要访问数据库，先清除失权时可能已投递的中断。
          Thread.interrupted();
          local.provenExit(
              entered ? ExecutionExitState.STUDIO_EXITED : ExecutionExitState.NOT_STARTED);
        }
      } catch (RuntimeException | Error failure) {
        if (!prepareSettled) {
          if (execution.prepared != null && execution.prepared.launch()) {
            try {
              execution.revertUnsentBeforeDispatch(ticket);
            } catch (RuntimeException | Error suppressed) {
              failure.addSuppressed(suppressed);
            }
          }
          execution.finishPrepare();
        }
        execution.abandon();
        throw failure;
      }
    }
  }

  private static EnvironmentCapabilityExecutionRequest buildRequest(Prepared prepared) {
    return new EnvironmentCapabilityExecutionRequest(
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
        new EnvironmentCapabilityCall(prepared.job().id().toString(), prepared.job().request()),
        prepared.remaining(),
        new EnvironmentCapabilityExecutionRequest.Execution(
            prepared.job().id(),
            prepared.identity().controlId(),
            prepared.identity().placement().cwd()));
  }

  private record Prepared(
      ShellJob job,
      TurnIdentity identity,
      ExecutionExitFact fact,
      boolean launch,
      Duration remaining) {}

  private ShellJob lock(HarnessStore.Transaction tx, Long id) {
    ShellJob peek = tx.shellJobs().find(id).orElse(null);
    if (peek == null) {
      return null;
    }
    // 终态会在 Work 锁之后写所属线程的命令并唤醒它，只有持有执行树锁才允许这一顺序。
    ThreadTreeLocks.lockForThread(tx, peek.threadId());
    if (tx.threads().lock(peek.threadId()).isEmpty()) {
      return null;
    }
    tx.tools().lock(id);
    return tx.shellJobs().lockForUpdate(id).orElse(null);
  }

  private TurnIdentity identity(HarnessStore.Transaction tx, ShellJob job) {
    return ((TurnStartPayload) tx.entries().find(job.turnStartEntryId()).orElseThrow().payload())
        .identity();
  }

  private ShellJob recheck(HarnessStore.Transaction tx, ShellJob job) {
    ThreadState thread = tx.threads().find(job.threadId()).orElseThrow();
    TurnIdentity identity = identity(tx, job);
    if (job.cancelReason() == null
        && (identity == null
            || identity.placement() == null
            || !identity.placement().environmentId().equals(job.environmentId().value())
            || !eligible.test(tx, thread, identity))) {
      job = job.requestCancellation(JobCancelReason.ACCESS_REVOKED, tx.now());
      tx.shellJobs().update(job);
      ExecutionExitFact fact = tx.exits().find(job.id()).orElse(null);
      if (fact != null && !fact.state().confirmed()) {
        tx.exits().markAccessRevoked(fact, tx.now());
      }
    } else if (job.cancelReason() == null && thread.executionControl().isStopped()) {
      job = job.requestCancellation(JobCancelReason.OWNER_STOPPED, tx.now());
      tx.shellJobs().update(job);
    }
    return job;
  }

  private Prepared prepare(
      HarnessStore.Transaction tx, ClaimedWork claim, ProcessorLeaseConfig config) {
    ShellJob job = lock(tx, claim.target().id());
    if (job == null || tx.work().lockClaimed(claim).isEmpty()) {
      return null;
    }
    if (job.status().terminal()) {
      tx.work().complete(claim);
      return new Prepared(job, null, null, false, Duration.ZERO);
    }
    job = recheck(tx, job);
    boolean launch = job.status() == ShellJobStatus.READY;
    if (launch && (job.cancelReason() != null || !job.deadlineAt().isAfter(tx.now()))) {
      job =
          ShellJobs.finish(
              tx,
              job,
              job.cancelReason() == null ? ShellJobStatus.TIMED_OUT : ShellJobStatus.CANCELLED,
              null);
      return new Prepared(job, null, null, false, Duration.ZERO);
    }
    if (launch) {
      job = job.start(tx.now());
      tx.shellJobs().update(job);
    }
    ExecutionExitFact fact = tx.exits().find(job.id()).orElse(null);
    if (fact == null) {
      fact =
          tx.exits()
              .register(
                  new ExecutionExitFact(
                      new ExecutionIdentity(
                          job.id(),
                          job.threadId(),
                          job.turnStartEntryId(),
                          job.id(),
                          1,
                          claim.leaseToken(),
                          ExecutionExitKind.JOB,
                          null,
                          job.environmentId(),
                          "process.exec"),
                      ExecutionExitState.UNCONFIRMED,
                      tx.now(),
                      null,
                      null,
                      null));
    }
    executions.ensureLeaseMargin(tx, claim, config);
    Duration remaining = Duration.between(tx.now(), job.deadlineAt());
    return new Prepared(
        job,
        identity(tx, job),
        fact,
        launch,
        remaining.isNegative() || remaining.isZero() ? Duration.ofMillis(1) : remaining);
  }

  public boolean cancel(Long jobId) {
    Execution execution = executions.execution(jobId);
    if (execution == null) {
      return false;
    }
    execution.refresh();
    return true;
  }

  /** 移交给其他节点重新接回：不调用 cancel/terminate；Transport listener 只确认退出，不写任务结果。 */
  @Override
  public void close() {
    executions.handover();
  }

  private enum ExecutionPhase {
    INIT,
    PREPARING,
    DISPATCHED,
    CLOSED
  }

  private final class Execution
      implements ClaimAdmissionGuard.GuardedExecution, EnvironmentCapabilityClaimListener {
    private final ClaimedWork claim;
    private final WorkHeartbeat heartbeat;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition prepareSettled = stateLock.newCondition();
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    private ExecutionPhase phase = ExecutionPhase.INIT;
    private Thread prepareThread;
    private volatile Prepared prepared;
    private volatile LocalExecutionHandle local;
    private volatile EnvironmentCapabilityExecutionHandle handle;
    private volatile boolean stopping;
    private volatile boolean overdue;

    Execution(ClaimedWork claim, ProcessorLeaseConfig config) {
      this.claim = claim;
      heartbeat =
          new WorkHeartbeat(
              store,
              scheduler,
              heartbeatWorker,
              config,
              this::abandon,
              this::inspect,
              this::applyIntent);
    }

    @Override
    public ClaimedWork claim() {
      return claim;
    }

    @Override
    public UUID claimToken() {
      return claim.leaseToken();
    }

    @Override
    public boolean claimReleased() {
      return isAbandoned();
    }

    boolean isAbandoned() {
      return abandoned.get();
    }

    boolean beginPrepare(ClaimAdmissionGuard.Ticket<Execution> ticket) {
      stateLock.lock();
      try {
        if (abandoned.get() || ended.get() || ticket.isSuperseded()) {
          phase = ExecutionPhase.CLOSED;
          return false;
        }
        phase = ExecutionPhase.PREPARING;
        prepareThread = Thread.currentThread();
        return true;
      } finally {
        stateLock.unlock();
      }
    }

    void bindLocal(LocalExecutionHandle handle) {
      stateLock.lock();
      try {
        this.local = handle;
      } finally {
        stateLock.unlock();
      }
    }

    boolean tryEnterDispatch(
        LocalExecutionHandle handle, ClaimAdmissionGuard.Ticket<Execution> ticket) {
      stateLock.lock();
      try {
        if (abandoned.get() || ended.get() || ticket.isSuperseded()) {
          return false;
        }
        if (!handle.attachBody(Thread.currentThread())) {
          return false;
        }
        phase = ExecutionPhase.DISPATCHED;
        prepareThread = null;
        prepareSettled.signalAll();
        return true;
      } finally {
        stateLock.unlock();
      }
    }

    void finishPrepare() {
      stateLock.lock();
      try {
        if (phase == ExecutionPhase.PREPARING) {
          phase = ExecutionPhase.CLOSED;
          prepareThread = null;
          prepareSettled.signalAll();
        }
      } finally {
        stateLock.unlock();
      }
    }

    private void awaitPrepareSettled() {
      stateLock.lock();
      try {
        if (Thread.currentThread() == prepareThread) {
          return;
        }
        boolean interrupted = false;
        while (phase == ExecutionPhase.PREPARING) {
          try {
            prepareSettled.await();
          } catch (InterruptedException e) {
            interrupted = true;
            break;
          }
        }
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      } finally {
        stateLock.unlock();
      }
    }

    ProcessResult rescheduleBeforePrepare(ClaimAdmissionGuard.Ticket<Execution> ticket) {
      if (executions.isClosed() || ticket.isSuperseded() || !ended.compareAndSet(false, true)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      boolean rescheduled =
          Boolean.TRUE.equals(
              store.transaction(
                  tx -> {
                    if (tx.work().lockClaimed(claim).isEmpty()) {
                      return false;
                    }
                    tx.work().reschedule(claim, RETRY_DELAY);
                    return true;
                  }));
      return rescheduled ? ProcessResult.RESCHEDULED : ProcessResult.LOST_OWNERSHIP;
    }

    ProcessResult revertUnsentBeforeDispatch(ClaimAdmissionGuard.Ticket<Execution> ticket) {
      if (!ended.compareAndSet(false, true)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      boolean shouldReschedule = !executions.isClosed() && !ticket.isSuperseded();
      return store.transaction(
          tx -> {
            ShellJob job = lock(tx, claim.target().id());
            if (job == null || tx.work().lockClaimed(claim).isEmpty()) {
              return ProcessResult.LOST_OWNERSHIP;
            }
            if (job.status().terminal()) {
              tx.work().complete(claim);
              return ProcessResult.TERMINATED;
            }
            return settleUnsent(tx, job, shouldReschedule);
          });
    }

    ProcessResult deferAttachAbortedBeforeDispatch(ClaimAdmissionGuard.Ticket<Execution> ticket) {
      if (executions.isClosed() || ticket.isSuperseded() || !ended.compareAndSet(false, true)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      return store.transaction(
          tx -> {
            ShellJob job = lock(tx, claim.target().id());
            if (job == null || tx.work().lockClaimed(claim).isEmpty()) {
              return ProcessResult.LOST_OWNERSHIP;
            }
            if (job.status().terminal()) {
              tx.work().complete(claim);
              return ProcessResult.TERMINATED;
            }
            return settleUncertainOrAttach(tx, job);
          });
    }

    /** 失去所有权：不再写任务结果，等待 prepare/未发送回退收尾并中断仍在发送的线程。 */
    @Override
    public void abandon() {
      LocalExecutionHandle current;
      stateLock.lock();
      try {
        abandoned.set(true);
        current = local;
      } finally {
        stateLock.unlock();
      }
      if (current != null) {
        current.requestCancel();
      }
      awaitPrepareSettled();
      stateLock.lock();
      try {
        current = local;
      } finally {
        stateLock.unlock();
      }
      if (current != null) {
        current.requestCancel();
      }
      heartbeat.stop();
      executions.release(this);
    }

    /** 本节点已处理完这个 claim；发送线程可能还在收尾，不中断它。 */
    private void release() {
      abandoned.set(true);
      heartbeat.stop();
      executions.release(this);
    }

    void inspect(HarnessStore.Transaction tx) {
      if (abandoned.get() || ended.get()) {
        return;
      }
      ShellJob job = lock(tx, claim.target().id());
      if (job != null && !job.status().terminal()) {
        job = recheck(tx, job);
        stopping = job.cancelReason() != null;
        overdue = !job.deadlineAt().plus(EXIT_GRACE).isAfter(tx.now());
      }
    }

    void refresh() {
      if (abandoned.get() || ended.get()) {
        return;
      }
      boolean owned =
          Boolean.TRUE.equals(
              store.transaction(
                  tx -> {
                    inspect(tx);
                    return tx.work().lockClaimed(claim).isPresent();
                  }));
      if (owned) {
        applyIntent();
      }
    }

    void applyIntent() {
      EnvironmentCapabilityExecutionHandle current = handle;
      if (abandoned.get() || ended.get() || current == null) {
        return;
      }
      if (overdue) {
        if (abandoned.get() || !ended.compareAndSet(false, true)) {
          return;
        }
        try {
          current.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
          commitTerminal(
              ShellJobStatus.UNKNOWN,
              ToolResultJsonCodec.encode(
                  ToolResult.error(
                      claim.target().id().toString(),
                      "No terminal result before deadline and exit grace")),
              false);
        } finally {
          release();
        }
      } else if (stopping) {
        current.cancel();
      }
    }

    ProcessResult send(EnvironmentCapabilityExecutionRequest request) {
      try {
        if (prepared.launch()) {
          handle = transport.invoke(prepared.job().environmentId(), request, this);
        } else {
          handle =
              transport.attach(
                  prepared.job().environmentId(), prepared.job().id(), "process.exec", this);
        }
        refresh();
        return ProcessResult.STARTED;
      } catch (EnvironmentCapabilityBusyException busy) {
        if (prepared.launch()) {
          return fail(ShellJobStatus.FAILED, busy, true);
        }
        return defer(false);
      } catch (EnvironmentCapabilityUnavailableException unavailable) {
        return defer(prepared.launch());
      } catch (EnvironmentCapabilitySendUncertainException uncertain) {
        return defer(false);
      }
    }

    ProcessResult defer(boolean unsent) {
      if (abandoned.get() || !ended.compareAndSet(false, true)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      try {
        return store.transaction(
            tx -> {
              ShellJob job = lock(tx, claim.target().id());
              if (job == null || tx.work().lockClaimed(claim).isEmpty()) {
                return ProcessResult.LOST_OWNERSHIP;
              }
              if (job.status().terminal()) {
                tx.work().complete(claim);
                return ProcessResult.TERMINATED;
              }
              return unsent ? settleUnsent(tx, job, true) : settleUncertainOrAttach(tx, job);
            });
      } finally {
        release();
      }
    }

    /** 确定未发送的统一收敛：先恢复 READY；已取消或过 deadline 则立即终结并确认 NOT_STARTED。 */
    private ProcessResult settleUnsent(
        HarnessStore.Transaction tx, ShellJob job, boolean reschedule) {
      job = recheck(tx, job);
      if (job.status() == ShellJobStatus.RUNNING) {
        job = job.notSent(tx.now());
        tx.shellJobs().update(job);
      }
      if (job.cancelReason() != null || !job.deadlineAt().isAfter(tx.now())) {
        ShellJobs.finish(
            tx,
            job,
            job.cancelReason() == null ? ShellJobStatus.TIMED_OUT : ShellJobStatus.CANCELLED,
            null);
        return ProcessResult.TERMINATED;
      }
      if (reschedule) {
        tx.work().reschedule(claim, RETRY_DELAY);
        return ProcessResult.RESCHEDULED;
      }
      return ProcessResult.LOST_OWNERSHIP;
    }

    /** 发送不确定或重新 attach 失败：绝不恢复 READY、绝不伪造 NOT_STARTED。 */
    private ProcessResult settleUncertainOrAttach(HarnessStore.Transaction tx, ShellJob job) {
      job = recheck(tx, job);
      if (!job.deadlineAt().plus(EXIT_GRACE).isAfter(tx.now())) {
        ShellJobs.finish(
            tx,
            job,
            ShellJobStatus.UNKNOWN,
            ToolResultJsonCodec.encode(
                ToolResult.error(
                    job.id().toString(), "Environment unavailable beyond exit grace")));
        return ProcessResult.TERMINATED;
      }
      tx.work().reschedule(claim, RETRY_DELAY);
      return ProcessResult.RESCHEDULED;
    }

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
      if (abandoned.get() || ended.get()) {
        return;
      }
      var details = JsonValues.readTree(result.detailsJson());
      String outcome = details.path("process").path("outcome").asText();
      ShellJobStatus status =
          switch (outcome) {
            case "TIMED_OUT" -> ShellJobStatus.TIMED_OUT;
            case "CANCELLED" -> ShellJobStatus.CANCELLED;
            default -> result.error() || details.path("process").path("exitCode").asInt(0) != 0
                ? ShellJobStatus.FAILED
                : ShellJobStatus.SUCCEEDED;
          };
      ToolResult value =
          ToolResultSanitizer.replaceNul(
              new ToolResult(
                  prepared.job().id().toString(),
                  result.contents(),
                  result.error(),
                  result.detailsJson()));
      if (ToolResultJsonCodec.exceedsEncodedUtf8Bytes(value, MAX_RESULT_BYTES)) {
        fail(
            ShellJobStatus.FAILED,
            new IllegalArgumentException("process.exec result exceeds 1 MiB"),
            false);
      } else {
        complete(status, ToolResultJsonCodec.encode(value), false);
      }
    }

    @Override
    public void onError(Throwable error) {
      if (abandoned.get() || ended.get()) {
        return;
      }
      if (error instanceof EnvironmentCapabilityUnavailableException) {
        defer(false);
      } else if (error instanceof EnvironmentCapabilitySendUncertainException) {
        fail(ShellJobStatus.UNKNOWN, error, false);
      } else {
        fail(
            error instanceof EnvironmentCapabilityCancelledException
                ? ShellJobStatus.CANCELLED
                : ShellJobStatus.FAILED,
            error,
            false);
      }
    }

    ProcessResult fail(ShellJobStatus status, Throwable failure, boolean confirmNotStarted) {
      String text =
          NullCharacters.replace(
              failure.getMessage() == null
                  ? failure.getClass().getSimpleName()
                  : failure.getMessage());
      if (text.length() > 16384) {
        text = text.substring(0, 16384);
      }
      return complete(
          status,
          ToolResultJsonCodec.encode(ToolResult.error(prepared.job().id().toString(), text)),
          confirmNotStarted);
    }

    ProcessResult complete(ShellJobStatus status, String result, boolean confirmNotStarted) {
      if (abandoned.get() || !ended.compareAndSet(false, true)) {
        return ProcessResult.LOST_OWNERSHIP;
      }
      try {
        return commitTerminal(status, result, confirmNotStarted);
      } finally {
        release();
      }
    }

    private ProcessResult commitTerminal(
        ShellJobStatus status, String result, boolean confirmNotStarted) {
      return store.transaction(
          tx -> {
            ShellJob job = lock(tx, claim.target().id());
            if (job != null
                && tx.work().lockClaimed(claim).isPresent()
                && !job.status().terminal()) {
              if (confirmNotStarted) {
                tx.exits()
                    .find(job.id())
                    .filter(fact -> !fact.state().confirmed())
                    .ifPresent(
                        fact -> tx.exits().confirm(fact, ExecutionExitState.NOT_STARTED, tx.now()));
              }
              ShellJobs.finish(tx, recheck(tx, job), status, result);
              return ProcessResult.TERMINATED;
            }
            return ProcessResult.LOST_OWNERSHIP;
          });
    }

    @Override
    public boolean readyToConfirmExit() {
      // The daemon may erase its replay record on ACK. The result must already be durable.
      return store.transaction(
          tx ->
              tx.shellJobs()
                  .find(claim.target().id())
                  .filter(job -> !job.status().terminal())
                  .isEmpty());
    }

    @Override
    public void onExitConfirmed() {
      confirmer.confirm(prepared.fact(), ExecutionExitState.REMOTE_ACKNOWLEDGED);
    }
  }
}
