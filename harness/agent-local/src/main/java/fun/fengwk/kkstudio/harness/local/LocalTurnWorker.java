package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAbort;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAnswer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAttach;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnSteer;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Reconciles a durable Local turn on the READY owner. A claim never grants a second launch. */
public final class LocalTurnWorker implements Consumer<ClaimedWork> {
  public static final WorkTargetType TYPE = WorkTargetType.driver("LOCAL_TURN", true, 30);
  private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(5);
  private static final int MAX_EVENTS_PER_CLAIM = 128;

  private final EnvironmentLocalTurnClients clients;
  private final Journal journal;

  public LocalTurnWorker(EnvironmentLocalTurnClients clients, Journal journal) {
    this.clients = Objects.requireNonNull(clients, "clients");
    this.journal = Objects.requireNonNull(journal, "journal");
  }

  @Override
  public void accept(ClaimedWork claim) {
    if (!TYPE.equals(claim.target().type()) || claim.requiredEnvironmentId() == null) {
      throw new IllegalArgumentException("Expected an environment-affine LOCAL_TURN claim");
    }
    try {
      var client = clients.localTurn(claim.requiredEnvironmentId().value());
      if (client.isPresent()) {
        reconcile(claim, client.get());
      }
    } catch (ClaimLostSignal lost) {
      return;
    } catch (IOException
        | ExecutionException
        | TimeoutException
        | EnvironmentCapabilityUnavailableException disconnected) {
      // A missing reply proves nothing. The next claim must ATTACH before sending control.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    journal.yield(claim);
  }

  private void reconcile(ClaimedWork claim, EnvironmentLocalTurnClient client)
      throws IOException, ExecutionException, InterruptedException, TimeoutException {
    var route = client.routeIdentity();
    if (!route.environmentId().equals(claim.requiredEnvironmentId().value())) {
      throw new IllegalArgumentException("Local turn client belongs to another Environment");
    }
    String turnId = claim.target().id().toString();
    Launch launch = journal.prepare(claim, route);
    if (launch == null) {
      return;
    }
    String executionId = launch.authorization().getExecutionId();
    LocalTurnResult snapshot = exchange(client, attach(turnId, launch), executionId);
    if (!snapshot.getErrorCode().isEmpty()) {
      return;
    }
    // Reconcile an outstanding steer before acknowledging logical end or letting queued input
    // advance to another turn. Reusing the request identity reads the daemon's durable receipt.
    if (!launch.abort()
        && !snapshot.getStreamEpoch().isEmpty()
        && snapshot.getStreamEpoch().equals(launch.epoch())) {
      var steer = journal.reserveSteer(claim, route, snapshot);
      if (steer != null) {
        var reply =
            exchange(
                client,
                request(turnId)
                    .setRequestId(steer.requestId())
                    .setSteer(
                        LocalTurnSteer.newBuilder()
                            .setExecutionId(executionId)
                            .setInput(steer.input()))
                    .build(),
                executionId);
        if ("DELIVERY_PENDING".equals(reply.getErrorCode())
            || "JOURNAL_UNAVAILABLE".equals(reply.getErrorCode())
            || "BUSY".equals(reply.getErrorCode())
            || "UNAVAILABLE".equals(reply.getErrorCode())) {
          return;
        }
        journal.recordSteer(claim, route, steer, reply);
      }
    }
    journal.observe(claim, route, snapshot);
    if (snapshot.getState() == LocalTurnState.LOCAL_TURN_NOT_STARTED) {
      if (!launch.accepted()
          && !launch.abort()
          && launch.isOriginalRoute(route)
          && launch.epoch().isEmpty()
          && launch.cursor() == 0
          && snapshot.getHistory() == LocalTurnHistory.LOCAL_HISTORY_UNAVAILABLE
          && snapshot.getStreamEpoch().isEmpty()
          && snapshot.getLastCursor() == 0
          && !snapshot.hasTerminal()
          && !snapshot.hasExit()) {
        // Recheck the claim and current stop/abandon intent after the network exchange.
        journal.beforeStart(claim, route);
        var start =
            request(turnId)
                .setStart(
                    LocalTurnStart.newBuilder()
                        .setAuthorization(launch.authorization())
                        .setPlan(launch.plan()))
                .build();
        var reply = exchange(client, start, executionId);
        if (reply.getErrorCode().isEmpty()) {
          journal.observe(claim, route, reply);
        }
      }
      return; // A subsequent ATTACH establishes the stream coordinates.
    }
    if (launch.abort() && isLive(snapshot.getState())) {
      journal.beforeControl(claim, route, null);
      exchange(
          client,
          request(turnId)
              .setRequestId("abort:" + executionId)
              .setAbort(LocalTurnAbort.newBuilder().setExecutionId(executionId))
              .build(),
          executionId);
    } else if (!launch.abort()
        && isLive(snapshot.getState())
        && launch.answer() != null
        && launch.answer().questionId().equals(snapshot.getQuestionId())) {
      Answer answer = launch.answer();
      journal.beforeControl(claim, route, answer);
      var reply =
          exchange(
              client,
              request(turnId)
                  .setRequestId(answer.requestId().toString())
                  .setAnswer(
                      LocalTurnAnswer.newBuilder()
                          .setExecutionId(executionId)
                          .setQuestionId(answer.questionId())
                          .setAnswerJson(answer.answerJson()))
                  .build(),
              executionId);
      journal.recordAnswer(claim, route, answer, reply);
    }
    drain(claim, client, launch, snapshot);
  }

  private void drain(
      ClaimedWork claim, EnvironmentLocalTurnClient client, Launch launch, LocalTurnResult snapshot)
      throws IOException {
    String epoch = snapshot.getStreamEpoch();
    if (snapshot.getHistory() != LocalTurnHistory.LOCAL_HISTORY_COMPLETE
        || epoch.isEmpty()
        || (!launch.epoch().isEmpty() && !launch.epoch().equals(epoch))
        || snapshot.getLastCursor() <= launch.cursor()) {
      return;
    }
    // Only read the snapshot's retained range. No idle stream holds a claim while a question
    // waits for a human or while the supervisor is still reclaiming the process scope.
    var open =
        AgentTurnOpen.newBuilder()
            .setTurnId(claim.target().id().toString())
            .setExecutionId(launch.authorization().getExecutionId())
            .setStreamEpoch(epoch)
            .setCommittedCursor(launch.cursor())
            .build();
    try (var stream = client.subscribe(open)) {
      long tail = Math.min(snapshot.getLastCursor(), launch.cursor() + MAX_EVENTS_PER_CLAIM);
      for (long cursor = launch.cursor() + 1; cursor <= tail; cursor++) {
        AgentTurnEvent event = stream.readEvent();
        if (!event.getTurnId().equals(open.getTurnId())
            || !event.getStreamEpoch().equals(epoch)
            || event.getCursor() != cursor) {
          throw new IOException("Local turn journal returned a different stream or cursor");
        }
        journal.commitEvent(claim, client.routeIdentity(), event);
        stream.acknowledge(cursor);
      }
      stream.finish();
    }
  }

  private static LocalTurnControl attach(String turnId, Launch launch) {
    return request(turnId)
        .setAttach(
            LocalTurnAttach.newBuilder()
                .setAuthorization(launch.authorization())
                .setStreamEpoch(launch.epoch())
                .setCommittedCursor(launch.cursor()))
        .build();
  }

  private static LocalTurnControl.Builder request(String turnId) {
    return LocalTurnControl.newBuilder()
        .setTurnId(turnId)
        .setRequestId(UUID.randomUUID().toString());
  }

  private static LocalTurnResult exchange(
      EnvironmentLocalTurnClient client, LocalTurnControl request, String executionId)
      throws ExecutionException, InterruptedException, TimeoutException, IOException {
    var result =
        client
            .exchange(request, CONTROL_TIMEOUT)
            .get(CONTROL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    if (!request.getTurnId().equals(result.getTurnId())
        || !request.getRequestId().equals(result.getRequestId())
        || (!executionId.equals(result.getExecutionId())
            && (result.getErrorCode().isEmpty() || !result.getExecutionId().isEmpty()))) {
      throw new IOException("Local turn control reply identity mismatch");
    }
    return result;
  }

  private static boolean isLive(LocalTurnState state) {
    return state == LocalTurnState.LOCAL_TURN_ACCEPTED
        || state == LocalTurnState.LOCAL_TURN_RUNNING;
  }

  /** Durable launch and stream coordinates; the route in authorization is immutable. */
  public record Launch(
      LocalLaunchAuthorization authorization,
      LocalTurnPlan plan,
      boolean accepted,
      String epoch,
      long cursor,
      boolean abort,
      Answer answer) {
    private boolean isOriginalRoute(LocalTurnRouteIdentity route) {
      return authorization.getDaemonInstanceId().equals(route.daemonInstanceId())
          && authorization.getRouteGeneration().equals(route.routeGeneration().toString());
    }
  }

  public record Answer(UUID requestId, String questionId, String answerJson) {}

  public record Steer(long sequence, String requestId, String input) {}

  /** All methods are lease-fenced. No method holds a database transaction during host I/O. */
  public interface Journal {
    /** Persists first launch authorization before returning; never issues a replacement. */
    Launch prepare(ClaimedWork claim, LocalTurnRouteIdentity route);

    /** Rejects when STOP or abandonment has invalidated permission to start. */
    void beforeStart(ClaimedWork claim, LocalTurnRouteIdentity route);

    void beforeControl(ClaimedWork claim, LocalTurnRouteIdentity route, Answer answer);

    /** Records ATTACH facts, without skipping replayable bodies or advancing the cursor. */
    void observe(ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnResult snapshot);

    void recordAnswer(
        ClaimedWork claim, LocalTurnRouteIdentity route, Answer answer, LocalTurnResult reply);

    Steer reserveSteer(ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnResult snapshot);

    void recordSteer(
        ClaimedWork claim, LocalTurnRouteIdentity route, Steer steer, LocalTurnResult reply);

    /** Commits Entry, private state and cursor together. Throws on a lost fence; no ACK follows. */
    void commitEvent(ClaimedWork claim, LocalTurnRouteIdentity route, AgentTurnEvent event);

    /** Returns the claim to the dispatcher, or completes Work if settlement is durable. */
    void yield(ClaimedWork claim);
  }
}
