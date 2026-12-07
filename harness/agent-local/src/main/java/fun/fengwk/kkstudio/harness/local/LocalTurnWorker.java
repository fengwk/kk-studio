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
    boolean reachable = false;
    try {
      var connection = gateway.connect(claim.requiredEnvironmentId().value());
      if (connection.isPresent()) {
        reachable = reconcile(claim, connection.orElseThrow());
      }
    } catch (ClaimLostSignal lost) {
      return;
    } catch (IOException disconnected) {
      // Missing or mismatched replies prove nothing. The next claim attaches the same execution.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    journal.yield(claim, reachable);
  }

  private boolean reconcile(ClaimedWork claim, Connection connection)
      throws IOException, InterruptedException {
    Route route = connection.route();
    if (!route.environmentId().equals(claim.requiredEnvironmentId().value())) {
      throw new IllegalArgumentException("Local connection belongs to another Environment");
    }
    Launch launch = journal.prepare(claim, route);
    if (launch == null) {
      return true;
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
      journal.observe(claim, route, snapshot);
      return false;
    }
    if (snapshot.state() == State.NOT_STARTED) {
      journal.observe(claim, route, snapshot);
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
        journal.observe(claim, route, reply);
      }
      return true;
    }

    if (!launch.abort() && !snapshot.epoch().isEmpty() && snapshot.epoch().equals(launch.epoch())) {
      var steer = journal.reserveSteer(claim, route, snapshot);
      if (steer != null) {
        Snapshot reply =
            connection.exchange(
                turnId,
                steer.requestId(),
                executionId,
                new LocalTurnGateway.Steer(steer.input(), steer.offered()));
        if (!reply.transientError()) {
          journal.recordSteer(claim, route, steer, reply);
        } else if (snapshot.terminal() != null) {
          // Resolve a pending command before allowing the next turn to harvest it.
          return false;
        }
      }
    }
    journal.observe(claim, route, snapshot);
    if (launch.abort() && snapshot.live()) {
      journal.beforeControl(claim, route, null);
      connection.exchange(turnId, "abort:" + executionId, executionId, new Abort());
    } else if (!launch.abort() && launch.answer() != null) {
      Answer answer = launch.answer();
      if (answer.offered() || snapshot.live() && answer.questionId().equals(snapshot.question())) {
        if (!answer.offered()) {
          journal.beforeControl(claim, route, answer);
        }
        Snapshot reply =
            connection.exchange(
                turnId,
                answer.requestId().toString(),
                executionId,
                new LocalTurnGateway.Answer(
                    answer.questionId(), answer.answerJson(), answer.offered()));
        if (!reply.transientError()) {
          journal.recordAnswer(claim, route, answer, reply);
        }
      }
    }
    drain(claim, connection, launch, snapshot);
    return snapshot.state() != State.UNKNOWN || snapshot.history() == History.COMPLETE;
  }

  private void drain(ClaimedWork claim, Connection connection, Launch launch, Snapshot snapshot)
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
      for (long cursor = launch.cursor() + 1; cursor <= tail; cursor++) {
        Event event = stream.read();
        if (!turnId.equals(event.turnId())
            || !epoch.equals(event.epoch())
            || event.cursor() != cursor) {
          throw new IOException("Local journal returned a different stream or cursor");
        }
        journal.commitEvent(claim, connection.route(), event);
        stream.acknowledge(cursor);
      }
      stream.finish();
    }
  }

  private static String nonce() {
    return UUID.randomUUID().toString();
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

  public record Steer(long sequence, String requestId, Input input, boolean offered) {}

  /** Write operations are lease-fenced; host I/O never runs in a database transaction. */
  public interface Journal {
    Launch prepare(ClaimedWork claim, Route route);

    void beforeStart(ClaimedWork claim, Route route);

    void beforeControl(ClaimedWork claim, Route route, Answer answer);

    void observe(ClaimedWork claim, Route route, Snapshot snapshot);

    void recordAnswer(ClaimedWork claim, Route route, Answer answer, Snapshot reply);

    Steer reserveSteer(ClaimedWork claim, Route route, Snapshot snapshot);

    void recordSteer(ClaimedWork claim, Route route, Steer steer, Snapshot reply);

    void commitEvent(ClaimedWork claim, Route route, Event event);

    void yield(ClaimedWork claim, boolean reachable);
  }
}
