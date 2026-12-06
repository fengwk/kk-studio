package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnExit;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnTerminal;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

class LocalTurnWorkerTest {

  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("51b65f0e-7bba-4b4b-a490-3a15c6bead1c");
  private static final UUID TURN_ID = UUID.fromString("7bb4d385-7052-4b9a-8c44-14273d2248fc");
  private static final String EXECUTION_ID = "02a84d0f-8d8c-43e5-b243-2e16c7fdc78b";
  private static final String EPOCH = "2af6949b-d318-4bef-982d-53708583a6f8";
  private static final LocalLaunchAuthorization AUTHORIZATION =
      LocalLaunchAuthorization.newBuilder()
          .setExecutionId(EXECUTION_ID)
          .setDaemonInstanceId("00640457-7011-4962-af4a-836c01589d62")
          .setRouteGeneration("d14aa232-4a95-4a2a-bf6d-4570cb5f258e")
          .setIssuedAtMillis(1_700_000_000_000L)
          .build();
  private static final LocalTurnPlan PLAN =
      LocalTurnPlan.newBuilder()
          .setRuntime("claude")
          .setModel("fake-model")
          .setCwd("/test-fixture")
          .setInput("test input")
          .build();
  private static final LocalTurnRouteIdentity ORIGINAL_ROUTE =
      new LocalTurnRouteIdentity(
          ENVIRONMENT_ID,
          "00640457-7011-4962-af4a-836c01589d62",
          UUID.fromString("d14aa232-4a95-4a2a-bf6d-4570cb5f258e"));
  private static final LocalTurnRouteIdentity REPLACEMENT_ROUTE =
      new LocalTurnRouteIdentity(
          ENVIRONMENT_ID,
          "d2f0af72-5acd-4d79-b105-fa2940aa4d45",
          UUID.fromString("6638d35a-66cd-4ee1-87cc-af6b6a8211bb"));

  @Test
  void lostStartReplyIsReconciledByReplacementWorkerUsingOriginalAuthorization() throws Exception {
    FakeJournal journal =
        new FakeJournal(new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, false, "", 0, false, null));
    FakeClient firstClient = new FakeClient(ORIGINAL_ROUTE);
    firstClient.reply(LocalTurnState.LOCAL_TURN_NOT_STARTED, "", 0);
    firstClient.failNextStart(new IOException("START may have reached daemon"));
    LocalTurnWorker firstWorker = worker(firstClient, journal);

    firstWorker.accept(claim());

    assertEquals(1, firstClient.countAction(LocalTurnControl.ActionCase.START));
    assertEquals(1, journal.yieldCount);
    assertEquals(List.of("prepare", "observe", "beforeStart", "yield"), journal.order);

    FakeClient replacementClient = new FakeClient(REPLACEMENT_ROUTE);
    replacementClient.reply(LocalTurnState.LOCAL_TURN_ACCEPTED, "", 0);
    worker(replacementClient, journal).accept(claim());

    LocalTurnControl attach = replacementClient.controls.get(0);
    assertEquals(LocalTurnControl.ActionCase.ATTACH, attach.getActionCase());
    assertEquals(AUTHORIZATION, attach.getAttach().getAuthorization());
    assertEquals("", attach.getAttach().getStreamEpoch());
    assertEquals(0, attach.getAttach().getCommittedCursor());
    assertEquals(0, replacementClient.countAction(LocalTurnControl.ActionCase.START));
    assertEquals(2, journal.yieldCount);
  }

  @Test
  void lostSteerReplyIsRecoveredWithTheSameRequestBeforeTerminalIsCommitted() {
    var journal =
        new FakeJournal(
            new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, EPOCH, 1, false, null));
    journal.steer = new LocalTurnWorker.Steer(2, "steer:2", "insert this");
    var first = new FakeClient(ORIGINAL_ROUTE);
    first.reply(LocalTurnState.LOCAL_TURN_RUNNING, EPOCH, 1);
    first.loseSteerReply = true;
    worker(first, journal).accept(claim());
    assertEquals(List.of("prepare", "yield"), journal.order);
    journal.order.clear();

    var second = new FakeClient(REPLACEMENT_ROUTE);
    second.reply(LocalTurnState.LOCAL_TURN_LOGICAL_END, EPOCH, 2);
    second.events.add(terminal(2));
    worker(second, journal).accept(claim());
    assertEquals(first.controls.get(1), second.controls.get(1));
    assertEquals(
        List.of("prepare", "steer:accepted", "observe", "commit:2", "ack:2", "yield"),
        journal.order);
  }

  @Test
  void terminalAndExitAreCommittedAsIndependentFactsBeforeTheirAcknowledgements() throws Exception {
    FakeJournal journal =
        new FakeJournal(
            new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, EPOCH, 0, false, null));
    FakeClient client = new FakeClient(ORIGINAL_ROUTE);
    client.reply(LocalTurnState.LOCAL_TURN_LOGICAL_END, EPOCH, 1);
    client.events.add(terminal(1));

    worker(client, journal).accept(claim());

    assertTrue(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
    assertEquals(List.of("prepare", "observe", "commit:1", "ack:1", "yield"), journal.order);
    assertEquals(0, client.open.getCommittedCursor());

    journal.order.clear();
    FakeClient replacement = new FakeClient(REPLACEMENT_ROUTE);
    replacement.reply(LocalTurnState.LOCAL_TURN_EXITED, EPOCH, 2);
    replacement.events.add(exit(2));
    worker(replacement, journal).accept(claim());

    assertTrue(journal.exitCommitted);
    assertEquals(List.of("prepare", "observe", "commit:2", "ack:2", "yield"), journal.order);
    assertEquals(1, replacement.open.getCommittedCursor());
    assertEquals(AUTHORIZATION, replacement.controls.get(0).getAttach().getAuthorization());
  }

  @Test
  void lostFenceDuringEventCommitRollsBackAndDoesNotAcknowledge() {
    FakeJournal journal =
        new FakeJournal(
            new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, EPOCH, 0, false, null));
    journal.loseFenceOnCommit = true;
    FakeClient client = new FakeClient(ORIGINAL_ROUTE);
    client.reply(LocalTurnState.LOCAL_TURN_RUNNING, EPOCH, 1);
    client.events.add(terminal(1));

    worker(client, journal).accept(claim());

    assertFalse(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
    assertEquals(List.of("prepare", "observe", "commit-attempt:1"), journal.order);
    assertTrue(client.acknowledgements.isEmpty());
    assertEquals(0, journal.yieldCount);
  }

  @Test
  void unknownStateAndEpochMismatchNeverCauseAnotherStartOrReplay() {
    FakeJournal journal =
        new FakeJournal(
            new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, false, EPOCH, 4, false, null));
    FakeClient unknownClient = new FakeClient(ORIGINAL_ROUTE);
    unknownClient.reply(LocalTurnState.LOCAL_TURN_UNKNOWN, EPOCH, 4);

    worker(unknownClient, journal).accept(claim());

    assertEquals(List.of(LocalTurnControl.ActionCase.ATTACH), actionCases(unknownClient));
    assertEquals(0, unknownClient.openCount);

    FakeClient mismatchClient = new FakeClient(ORIGINAL_ROUTE);
    mismatchClient.reply(
        LocalTurnState.LOCAL_TURN_RUNNING, "23b1eccf-5d5a-4d70-9c7f-d69999496c02", 9);
    worker(mismatchClient, journal).accept(claim());

    assertEquals(List.of(LocalTurnControl.ActionCase.ATTACH), actionCases(mismatchClient));
    assertEquals(0, mismatchClient.openCount);
    assertEquals(4, mismatchClient.controls.get(0).getAttach().getCommittedCursor());
  }

  @Test
  void stopAttachesBeforeAbortAndAbortReceiptDoesNotSettleExit() {
    var journal =
        new FakeJournal(
            new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, EPOCH, 1, true, null));
    var client = new FakeClient(REPLACEMENT_ROUTE);
    client.reply(LocalTurnState.LOCAL_TURN_RUNNING, EPOCH, 1);
    client.reply(LocalTurnState.LOCAL_TURN_RUNNING, EPOCH, 1);

    worker(client, journal).accept(claim());

    assertEquals(
        List.of(LocalTurnControl.ActionCase.ATTACH, LocalTurnControl.ActionCase.ABORT),
        actionCases(client));
    assertEquals(EXECUTION_ID, client.controls.get(1).getAbort().getExecutionId());
    assertFalse(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
  }

  private static LocalTurnWorker worker(FakeClient client, FakeJournal journal) {
    client.journal = journal;
    EnvironmentLocalTurnClients clients =
        environmentId -> {
          assertEquals(ENVIRONMENT_ID, environmentId);
          return Optional.of(client);
        };
    return new LocalTurnWorker(clients, journal);
  }

  private static ClaimedWork claim() {
    return new ClaimedWork(
        new WorkTarget(LocalTurnWorker.TYPE, TURN_ID),
        1,
        UUID.randomUUID(),
        Instant.parse("2030-01-01T00:00:00Z"),
        EnvironmentId.of(ENVIRONMENT_ID));
  }

  private static List<LocalTurnControl.ActionCase> actionCases(FakeClient client) {
    return client.controls.stream().map(LocalTurnControl::getActionCase).toList();
  }

  private static AgentTurnEvent terminal(long cursor) {
    return AgentTurnEvent.newBuilder()
        .setTurnId(TURN_ID.toString())
        .setStreamEpoch(EPOCH)
        .setCursor(cursor)
        .setTerminal(LocalTurnTerminal.newBuilder().setEventJson("{\"type\":\"turn_ended\"}"))
        .build();
  }

  private static AgentTurnEvent exit(long cursor) {
    return AgentTurnEvent.newBuilder()
        .setTurnId(TURN_ID.toString())
        .setStreamEpoch(EPOCH)
        .setCursor(cursor)
        .setExit(LocalTurnExit.newBuilder().setConfirmed(true).setCode(0))
        .build();
  }

  private static LocalTurnResult snapshot(
      LocalTurnControl request, LocalTurnState state, String epoch, long lastCursor) {
    return LocalTurnResult.newBuilder()
        .setTurnId(request.getTurnId())
        .setRequestId(request.getRequestId())
        .setExecutionId(EXECUTION_ID)
        .setState(state)
        .setHistory(
            epoch.isEmpty()
                ? LocalTurnHistory.LOCAL_HISTORY_UNAVAILABLE
                : LocalTurnHistory.LOCAL_HISTORY_COMPLETE)
        .setStreamEpoch(epoch)
        .setLastCursor(lastCursor)
        .build();
  }

  private static final class FakeJournal implements LocalTurnWorker.Journal {
    private LocalTurnWorker.Launch launch;
    private final List<String> order = new ArrayList<>();
    private boolean loseFenceOnCommit;
    private boolean logicalTerminalCommitted;
    private boolean exitCommitted;
    private int yieldCount;
    private LocalTurnWorker.Steer steer;

    private FakeJournal(LocalTurnWorker.Launch launch) {
      this.launch = launch;
    }

    @Override
    public LocalTurnWorker.Launch prepare(ClaimedWork claim, LocalTurnRouteIdentity route) {
      order.add("prepare");
      return launch;
    }

    @Override
    public void beforeStart(ClaimedWork claim, LocalTurnRouteIdentity route) {
      order.add("beforeStart");
    }

    @Override
    public void beforeControl(
        ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnWorker.Answer answer) {
      order.add("beforeControl");
    }

    @Override
    public void observe(ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnResult snapshot) {
      order.add("observe");
    }

    @Override
    public void recordAnswer(
        ClaimedWork claim,
        LocalTurnRouteIdentity route,
        LocalTurnWorker.Answer answer,
        LocalTurnResult reply) {
      throw new AssertionError("no answer is part of these scenarios");
    }

    @Override
    public LocalTurnWorker.Steer reserveSteer(
        ClaimedWork claim, LocalTurnRouteIdentity route, LocalTurnResult snapshot) {
      return steer;
    }

    @Override
    public void recordSteer(
        ClaimedWork claim,
        LocalTurnRouteIdentity route,
        LocalTurnWorker.Steer steer,
        LocalTurnResult reply) {
      assertEquals(this.steer, steer);
      assertEquals("{\"kind\":\"accepted\"}", reply.getControlReceiptJson());
      order.add("steer:accepted");
      this.steer = null;
    }

    @Override
    public void commitEvent(ClaimedWork claim, LocalTurnRouteIdentity route, AgentTurnEvent event) {
      order.add("commit-attempt:" + event.getCursor());
      if (loseFenceOnCommit) {
        throw new ClaimLostSignal();
      }
      if (event.hasTerminal()) {
        logicalTerminalCommitted = true;
      } else if (event.hasExit() && event.getExit().getConfirmed()) {
        exitCommitted = true;
      }
      launch =
          new LocalTurnWorker.Launch(
              launch.authorization(),
              launch.plan(),
              true,
              event.getStreamEpoch(),
              event.getCursor(),
              launch.abort(),
              launch.answer());
      order.set(order.size() - 1, "commit:" + event.getCursor());
    }

    @Override
    public void yield(ClaimedWork claim) {
      yieldCount++;
      order.add("yield");
    }
  }

  private static final class FakeClient implements EnvironmentLocalTurnClient {
    private final LocalTurnRouteIdentity route;
    private final ArrayDeque<LocalTurnResult> replies = new ArrayDeque<>();
    private final List<LocalTurnControl> controls = new ArrayList<>();
    private final List<AgentTurnEvent> events = new ArrayList<>();
    private final List<Long> acknowledgements = new ArrayList<>();
    private final List<IOException> startFailures = new ArrayList<>();
    private FakeJournal journal;
    private AgentTurnOpen open;
    private int openCount;
    private boolean loseSteerReply;

    private FakeClient(LocalTurnRouteIdentity route) {
      this.route = route;
    }

    private void reply(LocalTurnState state, String epoch, long lastCursor) {
      replies.add(
          LocalTurnResult.newBuilder()
              .setState(state)
              .setStreamEpoch(epoch)
              .setLastCursor(lastCursor)
              .build());
    }

    private void failNextStart(IOException failure) {
      startFailures.add(failure);
    }

    private long countAction(LocalTurnControl.ActionCase action) {
      return controls.stream().filter(control -> control.getActionCase() == action).count();
    }

    @Override
    public LocalTurnRouteIdentity routeIdentity() {
      return route;
    }

    @Override
    public CompletableFuture<LocalTurnResult> exchange(LocalTurnControl control, Duration timeout) {
      controls.add(control);
      if (control.getActionCase() == LocalTurnControl.ActionCase.START
          && !startFailures.isEmpty()) {
        return CompletableFuture.failedFuture(startFailures.remove(0));
      }
      if (control.hasSteer()) {
        if (loseSteerReply) {
          return CompletableFuture.failedFuture(new IOException("native steer receipt was lost"));
        }
        return CompletableFuture.completedFuture(
            snapshot(control, LocalTurnState.LOCAL_TURN_LOGICAL_END, EPOCH, 2).toBuilder()
                .setControlReceiptJson("{\"kind\":\"accepted\"}")
                .build());
      }
      LocalTurnResult data = replies.remove();
      return CompletableFuture.completedFuture(
          snapshot(control, data.getState(), data.getStreamEpoch(), data.getLastCursor()));
    }

    @Override
    public AgentTurnSubscription subscribe(AgentTurnOpen request) {
      open = request;
      openCount++;
      return new AgentTurnSubscription() {
        private int eventIndex;

        @Override
        public AgentTurnEvent readEvent() {
          return events.get(eventIndex++);
        }

        @Override
        public void acknowledge(long cursor) {
          assertEquals("commit:" + cursor, journal.order.get(journal.order.size() - 1));
          acknowledgements.add(cursor);
          journal.order.add("ack:" + cursor);
        }

        @Override
        public long receivedCursor() {
          return request.getCommittedCursor() + eventIndex;
        }

        @Override
        public long acknowledgedCursor() {
          return acknowledgements.isEmpty()
              ? open.getCommittedCursor()
              : acknowledgements.get(acknowledgements.size() - 1);
        }

        @Override
        public void finish() {}

        @Override
        public void close() {}
      };
    }
  }
}
