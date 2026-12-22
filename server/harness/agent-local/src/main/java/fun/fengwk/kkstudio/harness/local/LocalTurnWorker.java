package fun.fengwk.kkstudio.harness.local;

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
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** Reconciles one immutable execution generation before offering or consuming any work. */
public final class LocalTurnWorker implements Consumer<ClaimedWork> {
  public static final WorkTargetType TYPE = WorkTargetType.driver("LOCAL_TURN", true, 30);
  private static final int MAX_EVENTS_PER_CLAIM = 128;
  private final LocalTurnGateway gateway;
  private final Journal journal;

  public LocalTurnWorker(LocalTurnGateway gateway, Journal journal) {
    this.gateway = Objects.requireNonNull(gateway);
    this.journal = Objects.requireNonNull(journal);
  }

  @Override
  public void accept(ClaimedWork claim) {
    if (!TYPE.equals(claim.target().type()) || claim.requiredEnvironmentId() == null) {
      throw new IllegalArgumentException("Expected an environment-affine LOCAL_TURN claim");
    }
    Recheck recheck = new Recheck();
    try {
      var connection = gateway.connect(claim.requiredEnvironmentId().value());
      if (connection.isPresent()) {
        recheck.healthy = reconcile(claim, connection.orElseThrow(), recheck);
      }
    } catch (ClaimLostSignal lost) {
      return;
    } catch (IOException disconnected) {
      // A lost response proves neither delivery nor absence; keep any earlier committed progress.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    journal.yield(claim, recheck.progressed, recheck.healthy);
  }

  private boolean reconcile(ClaimedWork claim, Connection connection, Recheck recheck)
      throws IOException, InterruptedException {
    Route route = connection.route();
    if (!route.environmentId().equals(claim.requiredEnvironmentId().value())) {
      throw new IllegalArgumentException("Local connection belongs to another Environment");
    }
    Launch launch = journal.prepare(claim, route);
    if (launch == null) {
      return false;
    }
    UUID turnId = claim.target().id();
    UUID executionId = launch.authorization().executionId();
    boolean seal = launch.offered() && !launch.accepted() && launch.authorization().original(route);
    Snapshot snapshot =
        connection.exchange(
            turnId,
            nonce(),
            executionId,
            new Attach(launch.authorization(), launch.epoch(), launch.cursor(), seal));
    if (snapshot.noStart() != NoStart.UNSPECIFIED || !snapshot.error().isEmpty()) {
      observe(claim, route, snapshot, recheck);
      return false;
    }
    if (snapshot.state() == State.NOT_STARTED) {
      observe(claim, route, snapshot, recheck);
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
        journal.beforeStart(claim, route);
        Snapshot reply =
            connection.exchange(
                turnId, nonce(), executionId, new Start(launch.authorization(), launch.plan()));
        observe(claim, route, reply, recheck);
      }
      return false;
    }

    boolean sameCommittedEpoch =
        !launch.epoch().isEmpty() && launch.epoch().equals(snapshot.epoch());
    boolean uncertainControl = false;

    if (!launch.abort() && sameCommittedEpoch && snapshot.live()) {
      var jobStop = journal.reserveJobStop(claim, route);
      if (jobStop != null) {
        Snapshot reply =
            connection.exchange(
                turnId,
                jobStop.requestId(),
                executionId,
                new LocalTurnGateway.StopJob(jobStop.jobId(), false));
        journal.recordJobStop(claim, route, jobStop, reply);
        recheck.progressed = true;
      }
    }

    if (!launch.abort() && sameCommittedEpoch) {
      var steer = journal.reserveSteer(claim, route, snapshot);
      if (steer != null) {
        Snapshot reply =
            connection.exchange(
                turnId,
                steer.requestId(),
                executionId,
                new LocalTurnGateway.Steer(steer.input(), steer.offered()));
        if (!reply.transientError()) {
          boolean resolved = journal.recordSteer(claim, route, steer, reply);
          recheck.progressed |= resolved;
          uncertainControl = !resolved;
        } else if (snapshot.terminal() != null) {
          // Resolve the pending steer before allowing the next turn to harvest it.
          return false;
        } else {
          uncertainControl = true;
        }
      }
    }

    observe(claim, route, snapshot, recheck);

    Answer answer = launch.answer();
    if (launch.abort() && snapshot.live()) {
      journal.beforeControl(claim, route, null);
      connection.exchange(turnId, "abort:" + executionId, executionId, new Abort());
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
        if (!receiptOnly) {
          journal.beforeControl(claim, route, answer);
        }
        Snapshot reply =
            connection.exchange(
                turnId,
                answer.requestId().toString(),
                executionId,
                new LocalTurnGateway.Answer(answer.questionId(), answer.answerJson(), receiptOnly));
        boolean resolved = journal.recordAnswer(claim, route, answer, reply);
        recheck.progressed |= resolved;
        uncertainControl |= !resolved;
      }
    }

    drain(claim, connection, launch, snapshot, recheck);
    return !launch.abort()
        && sameCommittedEpoch
        && snapshot.live()
        && snapshot.history() == History.COMPLETE
        && !uncertainControl;
  }

  private void observe(ClaimedWork claim, Route route, Snapshot snapshot, Recheck recheck) {
    recheck.progressed |= journal.observe(claim, route, snapshot);
  }

  private void drain(
      ClaimedWork claim, Connection connection, Launch launch, Snapshot snapshot, Recheck recheck)
      throws IOException {
    String epoch = snapshot.epoch();
    if (snapshot.history() != History.COMPLETE
        || epoch.isEmpty()
        || (!launch.epoch().isEmpty() && !launch.epoch().equals(epoch))
        || (snapshot.lastCursor() <= launch.cursor()
            && snapshot.ackedCursor() >= launch.cursor())) {
      return;
    }
    UUID turnId = claim.target().id();
    try (var stream =
        connection.subscribe(
            turnId, launch.authorization().executionId(), epoch, launch.cursor())) {
      if (snapshot.ackedCursor() < launch.cursor()) {
        stream.acknowledge(launch.cursor());
      }
      long tail = Math.min(snapshot.lastCursor(), launch.cursor() + MAX_EVENTS_PER_CLAIM);
      var events = new ArrayList<Event>();
      int bytes = 0;
      for (long cursor = launch.cursor() + 1; cursor <= tail; cursor++) {
        Event event = stream.read();
        if (!turnId.equals(event.turnId())
            || !epoch.equals(event.epoch())
            || event.cursor() != cursor) {
          throw new IOException("Local journal returned a different stream or cursor");
        }
        int size = event.json() == null ? 0 : event.json().getBytes(StandardCharsets.UTF_8).length;
        if (!events.isEmpty() && bytes + size > 1024 * 1024) {
          break;
        }
        events.add(event);
        bytes += size;
      }
      if (!events.isEmpty()) {
        journal.commitEvents(claim, connection.route(), List.copyOf(events));
        recheck.progressed = true;
        stream.acknowledge(events.getLast().cursor());
      }
      stream.finish();
    }
  }

  private static String nonce() {
    return UUID.randomUUID().toString();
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
      Answer answer) {}

  public record Answer(UUID requestId, String questionId, String answerJson, boolean offered) {}

  public record JobStop(String jobId, String requestId) {}

  public record Steer(long sequence, String requestId, Input input, boolean offered) {}

  /** Write operations are lease-fenced; host I/O never runs in a database transaction. */
  public interface Journal {
    Launch prepare(ClaimedWork claim, Route route);

    void beforeStart(ClaimedWork claim, Route route);

    void beforeControl(ClaimedWork claim, Route route, Answer answer);

    boolean observe(ClaimedWork claim, Route route, Snapshot snapshot);

    boolean recordAnswer(ClaimedWork claim, Route route, Answer answer, Snapshot reply);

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
