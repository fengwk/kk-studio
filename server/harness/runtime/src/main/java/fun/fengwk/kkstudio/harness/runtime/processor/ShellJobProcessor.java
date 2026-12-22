package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionIdentity;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionLifecycle;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimAdmissionGuard;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedExecutionSupport;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkHeartbeat;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/** Durable background process.exec worker. Remote execution identity survives every claim. */
public final class ShellJobProcessor implements AutoCloseable {
  public static final Duration EXIT_GRACE = Duration.ofMinutes(1);
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_RESULT_BYTES = 1024 * 1024;

  /** 唯一回执接入点：在终态与 Work 完成的同一事务内执行。 */
  @FunctionalInterface
  public interface TerminalListener {
    void onTerminal(HarnessStore.Transaction tx, ThreadState thread, ShellJob job);
  }

  private final LocalExecutionLifecycle lifecycle;
  private final HarnessStore store;
  private final EnvironmentCapabilityTransport transport;
  private final Supplier<ProcessorLeaseConfig> leases;
  private final ScheduledExecutorService scheduler;
  private final Executor heartbeatWorker;
  private final ExecutionExitConfirmer confirmer;
  private final BiPredicate<HarnessStore.Transaction, TurnIdentity> eligible;
  private final TerminalListener terminal;
  private final ClaimedExecutionSupport<Execution> executions;

  public ShellJobProcessor(
      HarnessStore store,
      EnvironmentCapabilityTransport transport,
      Supplier<ProcessorLeaseConfig> leases,
      Clock clock,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker,
      LocalExecutionLifecycle lifecycle,
      ExecutionExitConfirmer confirmer,
      BiPredicate<HarnessStore.Transaction, TurnIdentity> eligible,
      TerminalListener terminal) {
    this.store = Objects.requireNonNull(store);
    this.transport = Objects.requireNonNull(transport);
    this.leases = Objects.requireNonNull(leases);
    Objects.requireNonNull(clock);
    this.lifecycle = Objects.requireNonNull(lifecycle);
    this.scheduler = Objects.requireNonNull(scheduler);
    this.heartbeatWorker = Objects.requireNonNull(heartbeatWorker);
    this.confirmer = Objects.requireNonNull(confirmer);
    this.eligible = Objects.requireNonNull(eligible);
    this.terminal = Objects.requireNonNull(terminal);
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
      ShellJob snapshot =
          store.transaction(tx -> tx.shellJobs().find(claim.target().id()).orElse(null));
      if (snapshot == null) {
        execution.abandon();
        return ProcessResult.LOST_OWNERSHIP;
      }
      try {
        UUID localId = UUID.randomUUID();
        var local =
            lifecycle.begin(
                new LocalExecutionIdentity(
                    localId,
                    snapshot.threadId(),
                    snapshot.turnStartEntryId(),
                    snapshot.id(),
                    1,
                    claim.leaseToken(),
                    ExecutionExitKind.TOOL),
                () ->
                    store.transaction(
                        tx -> {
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
          local.provenExit(ExecutionExitState.NOT_STARTED);
          execution.abandon();
          return execution.prepared != null && execution.prepared.job().status().terminal()
              ? ProcessResult.TERMINATED
              : ProcessResult.LOST_OWNERSHIP;
        }
        boolean entered = false;
        try {
          if (!execution.heartbeat.start(claim)
              || execution.abandoned.get()
              || !local.attachBody(Thread.currentThread())) {
            execution.abandon();
            return ProcessResult.LOST_OWNERSHIP;
          }
          entered = true;
          execution.send();
          return execution.deferred ? ProcessResult.RESCHEDULED : ProcessResult.STARTED;
        } finally {
          local.detachBody();
          local.provenExit(
              entered ? ExecutionExitState.STUDIO_EXITED : ExecutionExitState.NOT_STARTED);
        }
      } catch (RuntimeException | Error failure) {
        execution.abandon();
        throw failure;
      }
    }
  }

  private record Prepared(
      ShellJob job,
      TurnIdentity identity,
      ExecutionExitFact fact,
      boolean launch,
      Duration remaining) {}

  private ShellJob lock(HarnessStore.Transaction tx, UUID id) {
    ShellJob peek = tx.shellJobs().find(id).orElse(null);
    if (peek == null || tx.threads().lock(peek.threadId()).isEmpty()) {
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
            || !eligible.test(tx, identity))) {
      job = job.requestCancellation(ShellJobCancelReason.ACCESS_REVOKED, tx.now());
      tx.shellJobs().update(job);
      ExecutionExitFact fact = tx.exits().find(job.id()).orElse(null);
      if (fact != null && !fact.state().confirmed()) {
        tx.exits().markAccessRevoked(fact, tx.now());
      }
    } else if (job.cancelReason() == null && thread.executionControl().isStopped()) {
      job = job.requestCancellation(ShellJobCancelReason.OWNER_STOPPED, tx.now());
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
      ExecutionExitFact unsent = tx.exits().find(job.id()).orElse(null);
      if (unsent != null && !unsent.state().confirmed()) {
        store.afterCommit(() -> confirmer.confirm(unsent, ExecutionExitState.NOT_STARTED));
      }
      job =
          finish(
              tx,
              claim,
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
                      job.id(),
                      job.threadId(),
                      job.turnStartEntryId(),
                      job.id(),
                      1,
                      claim.leaseToken(),
                      ExecutionExitKind.JOB,
                      null,
                      job.environmentId(),
                      ExecutionExitState.UNCONFIRMED,
                      tx.now(),
                      null,
                      null,
                      null,
                      "process.exec"));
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

  private ShellJob finish(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ShellJob job,
      ShellJobStatus status,
      String result) {
    ShellJob finished = job.finish(status, result, tx.now());
    tx.shellJobs().update(finished);
    terminal.onTerminal(tx, tx.threads().find(job.threadId()).orElseThrow(), finished);
    tx.work().complete(claim);
    return finished;
  }

  public boolean cancel(UUID jobId) {
    Execution execution = executions.execution(jobId);
    if (execution == null) {
      return false;
    }
    execution.refresh();
    return true;
  }

  /** 不调用 cancel/terminate；旧 Transport listener 只允许确认退出，不再写任务结果。 */
  public void drain(Duration timeout) {
    Objects.requireNonNull(timeout);
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("drain timeout must not be negative");
    }
    for (Execution execution : executions.activeExecutions()) {
      execution.abandon();
      store.transaction(tx -> tx.work().release(execution.claim));
    }
    executions.close();
  }

  @Override
  public void close() {
    drain(Duration.ZERO);
  }

  private final class Execution
      implements ClaimAdmissionGuard.GuardedExecution, EnvironmentCapabilityExecutionListener {
    private final ClaimedWork claim;
    private final WorkHeartbeat heartbeat;
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final AtomicBoolean ended = new AtomicBoolean();
    private volatile Prepared prepared;
    private volatile EnvironmentCapabilityExecutionHandle handle;
    private volatile boolean stopping;
    private volatile boolean overdue;
    private volatile boolean deferred;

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
    public void abandon() {
      abandoned.set(true);
      heartbeat.stop();
      executions.release(this);
    }

    void inspect(HarnessStore.Transaction tx) {
      ShellJob job = lock(tx, claim.target().id());
      if (job != null && !job.status().terminal()) {
        job = recheck(tx, job);
        stopping = job.cancelReason() != null;
        overdue = !job.deadlineAt().plus(EXIT_GRACE).isAfter(tx.now());
      }
    }

    void refresh() {
      store.transaction(
          tx -> {
            inspect(tx);
            return null;
          });
      applyIntent();
    }

    void applyIntent() {
      EnvironmentCapabilityExecutionHandle current = handle;
      if (abandoned.get() || ended.get() || current == null) {
        return;
      }
      if (overdue) {
        current.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
        complete(
            ShellJobStatus.UNKNOWN,
            ToolResultJsonCodec.encode(
                ToolResult.error(
                    claim.target().id().toString(),
                    "No terminal result before deadline and exit grace")));
      } else if (stopping) {
        current.cancel();
      }
    }

    void send() {
      if (abandoned.get()) {
        return;
      }
      try {
        if (prepared.launch()) {
          var request =
              new EnvironmentCapabilityExecutionRequest(
                  EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                  new EnvironmentCapabilityCall(
                      prepared.job().id().toString(), prepared.job().request()),
                  prepared.remaining(),
                  new EnvironmentCapabilityExecutionRequest.Execution(
                      prepared.job().id(),
                      prepared.identity().turnId(),
                      prepared.identity().placement().cwd()));
          handle = transport.invoke(prepared.job().environmentId(), request, this);
        } else {
          handle =
              transport.attach(
                  prepared.job().environmentId(), prepared.job().id(), "process.exec", this);
        }
        refresh();
      } catch (EnvironmentCapabilityBusyException busy) {
        confirmer.confirm(prepared.fact(), ExecutionExitState.NOT_STARTED);
        fail(ShellJobStatus.FAILED, busy);
      } catch (EnvironmentCapabilityUnavailableException unavailable) {
        defer(prepared.launch());
      } catch (EnvironmentCapabilitySendUncertainException uncertain) {
        defer(false);
      }
    }

    void defer(boolean unsent) {
      deferred = true;
      store.transaction(
          tx -> {
            ShellJob job = lock(tx, claim.target().id());
            if (job != null
                && tx.work().lockClaimed(claim).isPresent()
                && !job.status().terminal()) {
              if (!job.deadlineAt().plus(EXIT_GRACE).isAfter(tx.now())) {
                finish(
                    tx,
                    claim,
                    job,
                    ShellJobStatus.UNKNOWN,
                    ToolResultJsonCodec.encode(
                        ToolResult.error(
                            job.id().toString(), "Environment unavailable beyond exit grace")));
              } else {
                if (unsent) {
                  tx.shellJobs().update(job.notSent(tx.now()));
                }
                tx.work().reschedule(claim, RETRY_DELAY);
              }
            }
            return null;
          });
      abandon();
    }

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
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
          new ToolResult(
              prepared.job().id().toString(),
              result.contents(),
              result.error(),
              result.detailsJson());
      if (ToolResultJsonCodec.exceedsEncodedUtf8Bytes(value, MAX_RESULT_BYTES)) {
        fail(
            ShellJobStatus.FAILED,
            new IllegalArgumentException("process.exec result exceeds 1 MiB"));
      } else {
        complete(status, ToolResultJsonCodec.encode(value));
      }
    }

    @Override
    public void onError(Throwable error) {
      if (error instanceof EnvironmentCapabilityUnavailableException) {
        defer(false);
      } else if (error instanceof EnvironmentCapabilitySendUncertainException) {
        fail(ShellJobStatus.UNKNOWN, error);
      } else {
        fail(
            error instanceof EnvironmentCapabilityCancelledException
                ? ShellJobStatus.CANCELLED
                : ShellJobStatus.FAILED,
            error);
      }
    }

    void fail(ShellJobStatus status, Throwable failure) {
      String text =
          failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
      if (text.length() > 16384) {
        text = text.substring(0, 16384);
      }
      complete(
          status,
          ToolResultJsonCodec.encode(ToolResult.error(prepared.job().id().toString(), text)));
    }

    void complete(ShellJobStatus status, String result) {
      if (abandoned.get() || !ended.compareAndSet(false, true)) {
        return;
      }
      try {
        store.transaction(
            tx -> {
              ShellJob job = lock(tx, claim.target().id());
              if (job != null
                  && tx.work().lockClaimed(claim).isPresent()
                  && !job.status().terminal()) {
                finish(tx, claim, recheck(tx, job), status, result);
              }
              return null;
            });
      } finally {
        abandon();
      }
    }

    @Override
    public void onExitConfirmed() {
      confirmer.confirm(prepared.fact(), ExecutionExitState.REMOTE_ACKNOWLEDGED);
    }
  }
}
