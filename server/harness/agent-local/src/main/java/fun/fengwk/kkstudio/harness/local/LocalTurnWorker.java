package fun.fengwk.kkstudio.harness.local;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Abort;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Attach;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Authorization;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Connection;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Start;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.spi.store.ClaimAdmissionGuard;
import fun.fengwk.kkstudio.harness.spi.store.ClaimedExecutionSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkHeartbeat;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Reconciles one immutable execution generation before offering or consuming any work. */
@Slf4j
public final class LocalTurnWorker implements Consumer<ClaimedWork>, AutoCloseable {
  public static final WorkTargetType TYPE = WorkTargetType.driver("LOCAL_EXECUTION", true, 30);
  private static final int MAX_EVENTS_PER_CLAIM = 128;
  private static final int MAX_DECISIONS_PER_CLAIM = 16;

  private final HarnessStore store;
  private final LocalTurnGateway gateway;
  private final Journal journal;
  private final Supplier<ProcessorLeaseConfig> leaseConfig;
  private final ScheduledExecutorService scheduler;
  private final Executor heartbeatWorker;
  private final ClaimedExecutionSupport<Execution> executions;

  public LocalTurnWorker(
      HarnessStore store,
      LocalTurnGateway gateway,
      Journal journal,
      Supplier<ProcessorLeaseConfig> leaseConfig,
      ScheduledExecutorService scheduler,
      Executor heartbeatWorker) {
    this.store = Objects.requireNonNull(store, "store");
    this.gateway = Objects.requireNonNull(gateway, "gateway");
    this.journal = Objects.requireNonNull(journal, "journal");
    this.leaseConfig = Objects.requireNonNull(leaseConfig, "leaseConfig");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.heartbeatWorker = Objects.requireNonNull(heartbeatWorker, "heartbeatWorker");
    this.executions = new ClaimedExecutionSupport<>(this.store, TYPE);
  }

  @Override
  public void accept(ClaimedWork claim) {
    Objects.requireNonNull(claim, "claim");
    if (!TYPE.equals(claim.target().type()) || claim.requiredEnvironmentId() == null) {
      throw new IllegalArgumentException("Expected an environment-affine LOCAL_EXECUTION claim");
    }
    ClaimAdmissionGuard.Ticket<Execution> ticket;
    try {
      ticket = executions.admit(claim);
    } catch (IllegalStateException closed) {
      if (executions.isClosed()) {
        releaseIfOwned(claim);
        return;
      }
      throw closed;
    }
    if (ticket == null) {
      return;
    }
    boolean releaseClaim = false;
    try (ticket) {
      ProcessorLeaseConfig config = Objects.requireNonNull(leaseConfig.get(), "leaseConfig");
      Execution execution = new Execution(claim, Thread.currentThread(), config);
      if (!ticket.attach(execution)) {
        if (executions.isClosed()) {
          releaseIfOwned(claim);
        }
        return;
      }
      try {
        if (!ensureLeaseMargin(claim, config)
            || !execution.startHeartbeat()
            || !execution.eligible()) {
          releaseClaim = executions.isClosed();
          return;
        }
        Recheck recheck = new Recheck();
        try {
          requireEligible(execution);
          var connection = gateway.connect(claim.requiredEnvironmentId().value());
          if (connection.isPresent()) {
            recheck.healthy = reconcile(execution, connection.orElseThrow(), recheck);
          }
        } catch (ClaimLostSignal lost) {
          releaseClaim = true;
          return;
        } catch (IOException disconnected) {
          // A lost response proves neither delivery nor absence; keep any earlier committed
          // progress.
          if (!execution.eligible()) {
            releaseClaim = executions.isClosed();
            return;
          }
        } catch (InterruptedException interrupted) {
          if (execution.abandoned() || executions.isClosed()) {
            Thread.interrupted();
            releaseClaim = executions.isClosed();
            return;
          }
          Thread.currentThread().interrupt();
        }
        if (!execution.eligible()) {
          releaseClaim = executions.isClosed();
          return;
        }
        journal.yield(claim, recheck.progressed, recheck.healthy);
      } finally {
        execution.finish();
        if (releaseClaim) {
          releaseIfOwned(claim);
        }
      }
    }
  }

  /** Stops admitting new claims, abandons in-flight reconciliations and releases their claims. */
  @Override
  public void close() {
    executions.handover();
  }

  private boolean ensureLeaseMargin(ClaimedWork claim, ProcessorLeaseConfig config) {
    return Boolean.TRUE.equals(
        store.transaction(
            tx -> {
              if (tx.work().lockClaimed(claim).isEmpty()) {
                return false;
              }
              executions.ensureLeaseMargin(tx, claim, config);
              return true;
            }));
  }

  private boolean claimOwned(ClaimedWork claim) {
    return Boolean.TRUE.equals(store.transaction(tx -> tx.work().lockClaimed(claim).isPresent()));
  }

  private void requireEligible(Execution execution) {
    if (!execution.eligible()) {
      throw new ClaimLostSignal();
    }
  }

  private void requireEligibleAndOwned(Execution execution) {
    requireEligible(execution);
    if (!claimOwned(execution.claim())) {
      execution.abandon();
      throw new ClaimLostSignal();
    }
    requireEligible(execution);
  }

  private void releaseIfOwned(ClaimedWork claim) {
    try {
      store.transaction(tx -> tx.work().release(claim));
    } catch (RuntimeException failure) {
      log.warn(
          "cannot release the claim of {} after stopping reconciliation; it remains until lease expiry",
          claim.target(),
          failure);
    }
  }

  private boolean reconcile(Execution execution, Connection connection, Recheck recheck)
      throws IOException, InterruptedException {
    ClaimedWork claim = execution.claim();
    Route route = connection.route();
    if (!route.environmentId().equals(claim.requiredEnvironmentId().value())) {
      throw new IllegalArgumentException("Local connection belongs to another Environment");
    }
    requireEligible(execution);
    Launch launch = journal.prepare(claim, route);
    if (launch == null) {
      return false;
    }
    Long runId = claim.target().id();
    Long executionId = launch.authorization().executionId();
    boolean seal = launch.offered() && !launch.accepted() && launch.authorization().original(route);
    requireEligibleAndOwned(execution);
    Snapshot snapshot =
        connection.exchange(
            runId,
            nonce(),
            executionId,
            new Attach(launch.authorization(), launch.epoch(), launch.cursor(), seal));
    requireEligible(execution);
    if (snapshot.noStart() != NoStart.UNSPECIFIED || !snapshot.error().isEmpty()) {
      observe(execution, route, snapshot, recheck);
      return false;
    }
    if (snapshot.state() == State.NOT_STARTED) {
      observe(execution, route, snapshot, recheck);
      if (!launch.offered()
          && !launch.accepted()
          && !launch.abort()
          && launch.plan() != null
          && launch.authorization().original(route)
          && launch.epoch().isEmpty()
          && launch.cursor() == 0
          && snapshot.history() == History.UNAVAILABLE
          && snapshot.epoch().isEmpty()
          && snapshot.lastCursor() == 0
          && snapshot.terminal() == null
          && !snapshot.exited()) {
        requireEligible(execution);
        journal.beforeStart(claim, route);
        requireEligibleAndOwned(execution);
        Snapshot reply =
            connection.exchange(
                runId,
                nonce(),
                executionId,
                new Start(launch.authorization(), launch.plan(), launch.approvals()));
        requireEligible(execution);
        observe(execution, route, reply, recheck);
      }
      return false;
    }

    boolean sameCommittedEpoch =
        !launch.epoch().isEmpty() && launch.epoch().equals(snapshot.epoch());
    boolean uncertainControl = false;

    if (!launch.abort() && sameCommittedEpoch && snapshot.live()) {
      requireEligible(execution);
      var jobStop = journal.reserveJobStop(claim, route);
      if (jobStop != null) {
        requireEligibleAndOwned(execution);
        Snapshot reply =
            connection.exchange(
                runId,
                jobStop.requestId(),
                executionId,
                new LocalTurnGateway.StopJob(jobStop.jobId()));
        requireEligible(execution);
        journal.recordJobStop(claim, route, jobStop, reply);
        recheck.progressed = true;
      }
    }

    if (!launch.abort() && sameCommittedEpoch) {
      requireEligible(execution);
      var steer = journal.reserveSteer(claim, route, snapshot);
      if (steer != null) {
        requireEligibleAndOwned(execution);
        Snapshot reply =
            connection.exchange(
                runId,
                steer.requestId(),
                executionId,
                new LocalTurnGateway.Steer(steer.input(), steer.offered()));
        requireEligible(execution);
        if (!reply.transientError()) {
          boolean resolved = journal.recordSteer(claim, route, steer, reply);
          recheck.progressed |= resolved;
          uncertainControl = !resolved;
        } else {
          // 持续 DELIVERY_PENDING 不提前返回；照常 observe/drain，逻辑终止后落史对账并停止查询。
          uncertainControl = true;
        }
      }
    }

    if (launch.approvals() && !launch.abort() && sameCommittedEpoch && snapshot.live()) {
      decideApprovals(execution, connection, executionId, recheck);
    }

    observe(execution, route, snapshot, recheck);

    Answer answer = launch.answer();
    if (launch.abort() && snapshot.live()) {
      requireEligible(execution);
      journal.beforeControl(claim, route, null);
      requireEligibleAndOwned(execution);
      connection.exchange(runId, "abort:" + executionId, executionId, new Abort());
      requireEligible(execution);
    }
    if (answer != null) {
      boolean receiptOnly = answer.offered();
      boolean freshAnswerAllowed =
          !launch.abort()
              && !receiptOnly
              && snapshot.live()
              && sameCommittedEpoch
              && answer.questionId().equals(snapshot.question());
      if (freshAnswerAllowed || receiptOnly) {
        requireEligible(execution);
        if (!receiptOnly) {
          journal.beforeControl(claim, route, answer);
        }
        requireEligibleAndOwned(execution);
        Snapshot reply =
            connection.exchange(
                runId,
                answer.requestId().toString(),
                executionId,
                new LocalTurnGateway.Answer(answer.questionId(), answer.answerJson(), receiptOnly));
        requireEligible(execution);
        boolean resolved = journal.recordAnswer(claim, route, answer, reply);
        recheck.progressed |= resolved;
        uncertainControl |= !resolved;
      }
    }

    drain(execution, connection, launch, snapshot, recheck);
    return !launch.abort()
        && sameCommittedEpoch
        && snapshot.live()
        && snapshot.history() == History.COMPLETE
        && !uncertainControl;
  }

  /**
   * Delivers recorded decisions. A decision whose reply was lost is sent again: the native side
   * never reuses an approval ID, so repeating it cannot grant another request.
   */
  private void decideApprovals(
      Execution execution, Connection connection, Long executionId, Recheck recheck)
      throws IOException, InterruptedException {
    ClaimedWork claim = execution.claim();
    Route route = connection.route();
    for (int count = 0; count < MAX_DECISIONS_PER_CLAIM; count++) {
      requireEligible(execution);
      Decision decision = journal.nextDecision(claim, route);
      if (decision == null) {
        return;
      }
      requireEligibleAndOwned(execution);
      Snapshot reply =
          connection.exchange(
              claim.target().id(),
              nonce(),
              executionId,
              new LocalTurnGateway.Approve(
                  decision.approvalId(), decision.allow(), decision.reason()));
      requireEligible(execution);
      if (!journal.recordDecision(claim, route, decision, reply)) {
        return;
      }
      recheck.progressed = true;
    }
  }

  private void observe(Execution execution, Route route, Snapshot snapshot, Recheck recheck) {
    requireEligible(execution);
    recheck.progressed |= journal.observe(execution.claim(), route, snapshot);
  }

  private void drain(
      Execution execution, Connection connection, Launch launch, Snapshot snapshot, Recheck recheck)
      throws IOException {
    ClaimedWork claim = execution.claim();
    String epoch = snapshot.epoch();
    if (snapshot.history() != History.COMPLETE
        || epoch.isEmpty()
        || (!launch.epoch().isEmpty() && !launch.epoch().equals(epoch))
        || (snapshot.lastCursor() <= launch.cursor()
            && snapshot.ackedCursor() >= launch.cursor())) {
      return;
    }
    Long runId = claim.target().id();
    requireEligibleAndOwned(execution);
    try (var stream =
        connection.subscribe(runId, launch.authorization().executionId(), epoch, launch.cursor())) {
      execution.bindStream(stream);
      try {
        if (snapshot.ackedCursor() < launch.cursor()) {
          requireEligibleAndOwned(execution);
          stream.acknowledge(launch.cursor());
        }
        long tail = Math.min(snapshot.lastCursor(), launch.cursor() + MAX_EVENTS_PER_CLAIM);
        var events = new ArrayList<Event>();
        int bytes = 0;
        for (long cursor = launch.cursor() + 1; cursor <= tail; cursor++) {
          requireEligible(execution);
          Event event = stream.read();
          requireEligible(execution);
          if (!runId.equals(event.runId())
              || !epoch.equals(event.epoch())
              || event.cursor() != cursor) {
            throw new IOException("Local journal returned a different stream or cursor");
          }
          int size =
              event.json() == null ? 0 : event.json().getBytes(StandardCharsets.UTF_8).length;
          if (!events.isEmpty() && bytes + size > 1024 * 1024) {
            break;
          }
          events.add(event);
          bytes += size;
        }
        if (!events.isEmpty()) {
          requireEligible(execution);
          journal.commitEvents(claim, connection.route(), List.copyOf(events));
          recheck.progressed = true;
          requireEligibleAndOwned(execution);
          stream.acknowledge(events.getLast().cursor());
        }
        requireEligible(execution);
        stream.finish();
      } finally {
        execution.unbindStream(stream);
      }
    }
  }

  private static String nonce() {
    return UUID.randomUUID().toString();
  }

  private static void closeQuietly(LocalTurnGateway.Stream stream) {
    try {
      stream.close();
    } catch (IOException | RuntimeException failure) {
      log.warn("failed to close local turn stream during abandon", failure);
    }
  }

  private final class Execution implements ClaimAdmissionGuard.GuardedExecution {
    private final ClaimedWork claim;
    private final WorkHeartbeat heartbeat;
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final ReentrantLock stateLock = new ReentrantLock();
    private Thread runner;
    private LocalTurnGateway.Stream activeStream;
    private boolean finished;

    private Execution(ClaimedWork claim, Thread runner, ProcessorLeaseConfig config) {
      this.claim = claim;
      this.runner = runner;
      this.heartbeat = new WorkHeartbeat(store, scheduler, heartbeatWorker, config, this::abandon);
    }

    @Override
    public ClaimedWork claim() {
      return claim;
    }

    private boolean startHeartbeat() {
      return !abandoned.get() && heartbeat.start(claim);
    }

    private boolean abandoned() {
      return abandoned.get();
    }

    private boolean eligible() {
      return !abandoned.get() && !executions.isClosed();
    }

    private void bindStream(LocalTurnGateway.Stream stream) {
      LocalTurnGateway.Stream toClose = null;
      stateLock.lock();
      try {
        if (abandoned.get() || finished) {
          toClose = stream;
        } else {
          activeStream = stream;
        }
      } finally {
        stateLock.unlock();
      }
      if (toClose != null) {
        closeQuietly(toClose);
        throw new ClaimLostSignal();
      }
    }

    private void unbindStream(LocalTurnGateway.Stream stream) {
      stateLock.lock();
      try {
        if (activeStream == stream) {
          activeStream = null;
        }
      } finally {
        stateLock.unlock();
      }
    }

    @Override
    public void abandon() {
      LocalTurnGateway.Stream streamToClose;
      stateLock.lock();
      try {
        abandoned.set(true);
        if (runner != null && runner != Thread.currentThread()) {
          // Interrupt inside the lock so finish() guarantees no late interrupt hits a recycled
          // worker thread.
          runner.interrupt();
        }
        streamToClose = activeStream;
        activeStream = null;
      } finally {
        stateLock.unlock();
      }
      if (streamToClose != null) {
        closeQuietly(streamToClose);
      }
      heartbeat.stop();
      executions.release(this);
    }

    private void finish() {
      stateLock.lock();
      try {
        finished = true;
        runner = null;
        activeStream = null;
      } finally {
        stateLock.unlock();
      }
      if (abandoned.get()) {
        Thread.interrupted();
      }
      heartbeat.stop();
      executions.release(this);
    }
  }

  private static final class Recheck {
    private boolean progressed;
    private boolean healthy;
  }

  public record Launch(
      Authorization authorization,
      PreparedPlan plan,
      boolean accepted,
      boolean offered,
      String epoch,
      long cursor,
      boolean abort,
      Answer answer,
      boolean approvals) {}

  public record Answer(UUID requestId, String questionId, String answerJson, boolean offered) {}

  public record Decision(String approvalId, boolean allow, String reason) {}

  public record JobStop(String jobId, String requestId) {}

  public record Steer(String requestId, Input input, boolean offered) {}

  /** Write operations are lease-fenced; host I/O never runs in a database transaction. */
  public interface Journal {
    Launch prepare(ClaimedWork claim, Route route);

    void beforeStart(ClaimedWork claim, Route route);

    void beforeControl(ClaimedWork claim, Route route, Answer answer);

    boolean observe(ClaimedWork claim, Route route, Snapshot snapshot);

    boolean recordAnswer(ClaimedWork claim, Route route, Answer answer, Snapshot reply);

    /** The next undelivered approval decision, including one implied by YOLO; null when none. */
    Decision nextDecision(ClaimedWork claim, Route route);

    /** Returns whether the reply settled this delivery. */
    boolean recordDecision(ClaimedWork claim, Route route, Decision decision, Snapshot reply);

    default JobStop reserveJobStop(ClaimedWork claim, Route route) {
      return null;
    }

    default void recordJobStop(ClaimedWork claim, Route route, JobStop stop, Snapshot reply) {}

    Steer reserveSteer(ClaimedWork claim, Route route, Snapshot snapshot);

    boolean recordSteer(ClaimedWork claim, Route route, Steer steer, Snapshot reply);

    void commitEvents(ClaimedWork claim, Route route, List<Event> events);

    void yield(ClaimedWork claim, boolean progressed, boolean healthy);
  }
}
