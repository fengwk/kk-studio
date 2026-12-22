package fun.fengwk.kkstudio.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Attach;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Authorization;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Control;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Start;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

class LocalTurnWorkerTest {

  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("51b65f0e-7bba-4b4b-a490-3a15c6bead1c");
  private static final UUID TURN_ID = UUID.fromString("7bb4d385-7052-4b9a-8c44-14273d2248fc");
  private static final UUID EXECUTION_ID = UUID.fromString("02a84d0f-8d8c-43e5-b243-2e16c7fdc78b");
  private static final String EPOCH = "2af6949b-d318-4bef-982d-53708583a6f8";
  private static final UUID ORIGINAL_INSTANCE =
      UUID.fromString("00640457-7011-4962-af4a-836c01589d62");
  private static final UUID ORIGINAL_GENERATION =
      UUID.fromString("d14aa232-4a95-4a2a-bf6d-4570cb5f258e");
  private static final Authorization AUTHORIZATION =
      new Authorization(
          EXECUTION_ID,
          UUID.randomUUID(),
          ORIGINAL_INSTANCE,
          ORIGINAL_GENERATION,
          1_700_000_000_000L);
  private static final PreparedPlan PLAN =
      new PreparedPlan(
          new LocalTurnPlan(
              "claude",
              "fake-model",
              "",
              "",
              List.of(),
              "/test-fixture",
              "",
              "",
              "",
              List.of(),
              false),
          new Input("test input", List.of()),
          null,
          List.of());
  private static final Route ORIGINAL_ROUTE =
      new Route(ENVIRONMENT_ID, ORIGINAL_INSTANCE, ORIGINAL_GENERATION);
  private static final Route REPLACEMENT_ROUTE =
      new Route(
          ENVIRONMENT_ID,
          UUID.fromString("d2f0af72-5acd-4d79-b105-fa2940aa4d45"),
          UUID.fromString("6638d35a-66cd-4ee1-87cc-af6b6a8211bb"));

  @Test
  void sendsPendingNativeJobStopOnceAndReplacementDoesNotResendUnknownDelivery() {
    var journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    journal.jobStop = new LocalTurnWorker.JobStop("native/a", "stable-request");
    var first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.RUNNING, EPOCH, 1));
    first.failNextJobStop = true;
    worker(first, journal).accept(claim());
    assertEquals(1, first.count(LocalTurnGateway.StopJob.class));
    assertEquals("stable-request", first.controls.get(1).requestId());
    var replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.RUNNING, EPOCH, 1));
    worker(replacement, journal).accept(claim());
    assertEquals(0, replacement.count(LocalTurnGateway.StopJob.class));
    journal.jobStop = new LocalTurnWorker.JobStop("native/b", "second-request");
    var delivered = new FakeConnection(REPLACEMENT_ROUTE);
    delivered.reply(snapshot(State.RUNNING, EPOCH, 1));
    delivered.reply(
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            EPOCH,
            0,
            1,
            "",
            "{\"kind\":\"accepted\"}",
            "",
            null,
            false,
            LocalTurnGateway.NoStart.UNSPECIFIED));
    worker(delivered, journal).accept(claim());
    assertTrue(journal.order.contains("job-stop:accepted"));
    assertEquals(1, delivered.count(LocalTurnGateway.StopJob.class));
  }

  @Test
  void lostStartReplyIsReconciledByReplacementWorkerUsingOriginalAuthorization() {
    FakeJournal journal = new FakeJournal(launch(false, false, "", 0, false));
    FakeConnection first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.NOT_STARTED, "", 0));
    first.failNextStart = new IOException("START may have reached daemon");

    worker(first, journal).accept(claim());

    assertEquals(1, first.count(Start.class));
    assertEquals(1, journal.yieldCount);
    assertEquals(List.of("prepare", "observe", "beforeStart", "yield:false:false"), journal.order);

    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.ACCEPTED, "", 0));
    worker(replacement, journal).accept(claim());

    Attach attach = (Attach) replacement.controls.get(0).control();
    assertEquals(AUTHORIZATION, attach.authorization());
    assertEquals("", attach.epoch());
    assertEquals(0, attach.cursor());
    assertEquals(0, replacement.count(Start.class));
    assertEquals(2, journal.yieldCount);
  }

  @Test
  void lostSteerReplyIsRecoveredWithSamePayloadBeforeTerminalIsCommitted() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    journal.steer =
        new LocalTurnWorker.Steer(2, "steer:2", new Input("insert this", List.of()), false);
    FakeConnection first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.RUNNING, EPOCH, 1));
    first.failNextSteer = true;

    worker(first, journal).accept(claim());
    assertEquals(List.of("prepare", "yield:false:false"), journal.order);
    journal.order.clear();
    journal.steer =
        new LocalTurnWorker.Steer(2, "steer:2", new Input("insert this", List.of()), true);

    FakeConnection second = new FakeConnection(REPLACEMENT_ROUTE);
    second.reply(withTerminal(snapshot(State.LOGICAL_END, EPOCH, 2)));
    second.events.add(terminal(2));
    worker(second, journal).accept(claim());

    var firstSteer = (LocalTurnGateway.Steer) first.controls.get(1).control();
    var secondSteer = (LocalTurnGateway.Steer) second.controls.get(1).control();
    assertEquals(first.controls.get(1).requestId(), second.controls.get(1).requestId());
    assertEquals(firstSteer.input(), secondSteer.input());
    assertFalse(firstSteer.receiptOnly());
    assertTrue(secondSteer.receiptOnly());
    assertEquals(
        List.of(
            "prepare",
            "steer:accepted",
            "observe",
            "ack:1",
            "commit:2",
            "ack:2",
            "yield:true:false"),
        journal.order);
  }

  @Test
  void terminalAndExitAreCommittedAsIndependentFactsBeforeTheirAcknowledgements() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.LOGICAL_END, EPOCH, 1));
    client.events.add(terminal(1));

    worker(client, journal).accept(claim());

    assertTrue(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
    assertEquals(
        List.of("prepare", "observe", "commit:1", "ack:1", "yield:true:false"), journal.order);
    assertEquals(0, client.openCursor);

    journal.order.clear();
    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.EXITED, EPOCH, 2));
    replacement.events.add(exit(2));
    worker(replacement, journal).accept(claim());

    assertTrue(journal.exitCommitted);
    assertEquals(
        List.of("prepare", "observe", "ack:1", "commit:2", "ack:2", "yield:true:false"),
        journal.order);
    assertEquals(1, replacement.openCursor);
    assertEquals(AUTHORIZATION, ((Attach) replacement.controls.get(0).control()).authorization());
  }

  @Test
  void lostFenceDuringEventCommitDoesNotAcknowledgeOrYield() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    journal.loseFenceOnCommit = true;
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.events.add(terminal(1));

    worker(client, journal).accept(claim());

    assertFalse(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
    assertEquals(List.of("prepare", "observe", "commit-attempt:1"), journal.order);
    assertTrue(client.acknowledgements.isEmpty());
    assertEquals(0, journal.yieldCount);
  }

  @Test
  void unknownStateAndEpochMismatchNeverCauseReplay() {
    FakeJournal journal = new FakeJournal(launch(false, false, EPOCH, 4, false));
    FakeConnection unknown = new FakeConnection(ORIGINAL_ROUTE);
    unknown.reply(withAckedCursor(snapshot(State.UNKNOWN, EPOCH, 4), 4));

    worker(unknown, journal).accept(claim());

    assertEquals(1, unknown.controls.size());
    assertTrue(unknown.controls.get(0).control() instanceof Attach);
    assertEquals(0, unknown.openCount);

    FakeConnection mismatch = new FakeConnection(ORIGINAL_ROUTE);
    mismatch.reply(snapshot(State.RUNNING, "23b1eccf-5d5a-4d70-9c7f-d69999496c02", 9));
    worker(mismatch, journal).accept(claim());

    assertEquals(1, mismatch.controls.size());
    assertTrue(mismatch.controls.get(0).control() instanceof Attach);
    assertEquals(0, mismatch.openCount);
    assertEquals(4, ((Attach) mismatch.controls.get(0).control()).cursor());
  }

  @Test
  void stopAttachesBeforeAbortAndAbortReceiptDoesNotSettleExit() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, true));
    FakeConnection client = new FakeConnection(REPLACEMENT_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.reply(snapshot(State.RUNNING, EPOCH, 1));

    worker(client, journal).accept(claim());

    assertTrue(client.controls.get(0).control() instanceof Attach);
    assertTrue(client.controls.get(1).control() instanceof LocalTurnGateway.Abort);
    assertEquals("abort:" + EXECUTION_ID, client.controls.get(1).requestId());
    assertFalse(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
  }

  @Test
  void healthyLiveExecutionWithoutNewEvidenceDoesNotCountAsProgress() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 0));

    worker(client, journal).accept(claim());

    assertEquals(List.of("prepare", "observe", "yield:false:true"), journal.order);
  }

  @Test
  void committedEventStillCountsAsProgressWhenAcknowledgementIsLost() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.events.add(terminal(1));
    client.failNextAck = true;

    worker(client, journal).accept(claim());

    assertTrue(journal.logicalTerminalCommitted);
    assertEquals(List.of("prepare", "observe", "commit:1", "yield:true:false"), journal.order);
  }

  @Test
  void unknownAnswerUsesOnlyReceiptLookupAfterStopEvenWithoutQuestionInSnapshot() {
    var answer = new LocalTurnWorker.Answer(UUID.randomUUID(), "question", "{}", true);
    LocalTurnWorker.Launch launch =
        new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, false, EPOCH, 0, true, answer);
    FakeJournal journal = new FakeJournal(launch);
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 0));
    client.reply(snapshot(State.RUNNING, EPOCH, 0));
    client.reply(snapshot(State.RUNNING, EPOCH, 0));

    worker(client, journal).accept(claim());

    assertTrue(client.controls.get(1).control() instanceof LocalTurnGateway.Abort);
    var answerControl = (LocalTurnGateway.Answer) client.controls.get(2).control();
    assertTrue(answerControl.receiptOnly());
    assertEquals(
        List.of("prepare", "observe", "beforeControl", "answer", "yield:true:false"),
        journal.order);
  }

  @Test
  void offeredUnacceptedOriginalExecutionRequestsSealOnAttach() {
    FakeJournal journal = new FakeJournal(launch(false, true, "", 0, false));
    FakeConnection original = new FakeConnection(ORIGINAL_ROUTE);
    original.reply(snapshot(State.NOT_STARTED, "", 0));

    worker(original, journal).accept(claim());

    assertTrue(((Attach) original.controls.get(0).control()).seal());

    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.NOT_STARTED, "", 0));
    worker(replacement, journal).accept(claim());
    assertFalse(((Attach) replacement.controls.get(0).control()).seal());
  }

  private static LocalTurnWorker.Launch launch(
      boolean accepted, boolean offered, String epoch, long cursor, boolean abort) {
    return new LocalTurnWorker.Launch(
        AUTHORIZATION, PLAN, accepted, offered, epoch, cursor, abort, null);
  }

  private static LocalTurnWorker worker(FakeConnection connection, FakeJournal journal) {
    connection.journal = journal;
    LocalTurnGateway gateway =
        environmentId -> {
          assertEquals(ENVIRONMENT_ID, environmentId);
          return Optional.of(connection);
        };
    return new LocalTurnWorker(gateway, journal);
  }

  private static ClaimedWork claim() {
    return new ClaimedWork(
        new WorkTarget(LocalTurnWorker.TYPE, TURN_ID),
        1,
        UUID.randomUUID(),
        Instant.parse("2030-01-01T00:00:00Z"),
        EnvironmentId.of(ENVIRONMENT_ID));
  }

  private static Snapshot snapshot(State state, String epoch, long lastCursor) {
    return new Snapshot(
        state,
        epoch.isEmpty() ? History.UNAVAILABLE : History.COMPLETE,
        epoch,
        0,
        lastCursor,
        "",
        "",
        "",
        null,
        state == State.EXITED,
        LocalTurnGateway.NoStart.UNSPECIFIED);
  }

  private static Snapshot withAckedCursor(Snapshot snapshot, long ackedCursor) {
    return new Snapshot(
        snapshot.state(),
        snapshot.history(),
        snapshot.epoch(),
        ackedCursor,
        snapshot.lastCursor(),
        snapshot.error(),
        snapshot.receipt(),
        snapshot.question(),
        snapshot.terminal(),
        snapshot.exited(),
        snapshot.noStart());
  }

  private static Snapshot withTerminal(Snapshot snapshot) {
    return new Snapshot(
        snapshot.state(),
        snapshot.history(),
        snapshot.epoch(),
        snapshot.ackedCursor(),
        snapshot.lastCursor(),
        snapshot.error(),
        snapshot.receipt(),
        snapshot.question(),
        "terminal",
        snapshot.exited(),
        snapshot.noStart());
  }

  private static Event terminal(long cursor) {
    return new Event(
        TURN_ID, EPOCH, cursor, EventKind.TERMINAL, "{\"type\":\"turn_ended\"}", false);
  }

  private static Event exit(long cursor) {
    return new Event(TURN_ID, EPOCH, cursor, EventKind.EXIT, "", true);
  }

  private static final class FakeJournal implements LocalTurnWorker.Journal {
    private LocalTurnWorker.Launch launch;
    private final List<String> order = new ArrayList<>();
    private boolean loseFenceOnCommit;
    private boolean logicalTerminalCommitted;
    private boolean exitCommitted;
    private int yieldCount;
    private LocalTurnWorker.Steer steer;
    private LocalTurnWorker.JobStop jobStop;

    @Override
    public LocalTurnWorker.JobStop reserveJobStop(ClaimedWork claim, Route route) {
      var stop = jobStop;
      jobStop = null;
      return stop;
    }

    @Override
    public void recordJobStop(
        ClaimedWork claim, Route route, LocalTurnWorker.JobStop stop, Snapshot reply) {
      assertEquals("{\"kind\":\"accepted\"}", reply.receipt());
      order.add("job-stop:accepted");
    }

    private FakeJournal(LocalTurnWorker.Launch launch) {
      this.launch = launch;
    }

    @Override
    public LocalTurnWorker.Launch prepare(ClaimedWork claim, Route route) {
      order.add("prepare");
      return launch;
    }

    @Override
    public void beforeStart(ClaimedWork claim, Route route) {
      order.add("beforeStart");
    }

    @Override
    public void beforeControl(ClaimedWork claim, Route route, LocalTurnWorker.Answer answer) {
      order.add("beforeControl");
    }

    @Override
    public boolean observe(ClaimedWork claim, Route route, Snapshot snapshot) {
      order.add("observe");
      return false;
    }

    @Override
    public boolean recordAnswer(
        ClaimedWork claim, Route route, LocalTurnWorker.Answer answer, Snapshot reply) {
      order.add("answer");
      return true;
    }

    @Override
    public LocalTurnWorker.Steer reserveSteer(ClaimedWork claim, Route route, Snapshot snapshot) {
      return steer;
    }

    @Override
    public boolean recordSteer(
        ClaimedWork claim, Route route, LocalTurnWorker.Steer steer, Snapshot reply) {
      assertEquals(this.steer, steer);
      assertEquals("{\"kind\":\"accepted\"}", reply.receipt());
      order.add("steer:accepted");
      this.steer = null;
      return true;
    }

    @Override
    public void commitEvents(ClaimedWork claim, Route route, List<Event> events) {
      for (Event event : events) {
        order.add("commit-attempt:" + event.cursor());
        if (loseFenceOnCommit) {
          throw new ClaimLostSignal();
        }
        if (event.kind() == EventKind.TERMINAL) {
          logicalTerminalCommitted = true;
        } else if (event.kind() == EventKind.EXIT && event.exited()) {
          exitCommitted = true;
        }
        launch =
            new LocalTurnWorker.Launch(
                launch.authorization(),
                launch.plan(),
                true,
                launch.offered(),
                event.epoch(),
                event.cursor(),
                launch.abort(),
                launch.answer());
        order.set(order.size() - 1, "commit:" + event.cursor());
      }
    }

    @Override
    public void yield(ClaimedWork claim, boolean progressed, boolean healthy) {
      yieldCount++;
      order.add("yield:" + progressed + ":" + healthy);
    }
  }

  private static final class FakeConnection implements LocalTurnGateway.Connection {
    private final Route route;
    private final ArrayDeque<Snapshot> replies = new ArrayDeque<>();
    private final List<Call> controls = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private final List<Long> acknowledgements = new ArrayList<>();
    private IOException failNextStart;
    private boolean failNextSteer;
    private boolean failNextJobStop;
    private boolean failNextAck;
    private int openCount;
    private long openCursor;
    private FakeJournal journal;

    private FakeConnection(Route route) {
      this.route = route;
    }

    private void reply(Snapshot snapshot) {
      replies.add(snapshot);
    }

    private long count(Class<?> marker) {
      return controls.stream().filter(call -> marker.isInstance(call.control())).count();
    }

    @Override
    public Route route() {
      return route;
    }

    @Override
    public Snapshot exchange(UUID turnId, String requestId, UUID executionId, Control control)
        throws IOException {
      controls.add(new Call(requestId, control));
      if (control instanceof LocalTurnGateway.StopJob && failNextJobStop) {
        failNextJobStop = false;
        throw new IOException("lost stop_job reply");
      }
      if (control instanceof Start && failNextStart != null) {
        IOException failure = failNextStart;
        failNextStart = null;
        throw failure;
      }
      if (control instanceof LocalTurnGateway.Steer && failNextSteer) {
        failNextSteer = false;
        throw new IOException("native steer receipt was lost");
      }
      if (control instanceof LocalTurnGateway.Steer) {
        return new Snapshot(
            State.LOGICAL_END,
            History.COMPLETE,
            EPOCH,
            0,
            2,
            "",
            "{\"kind\":\"accepted\"}",
            "",
            "terminal",
            false,
            LocalTurnGateway.NoStart.UNSPECIFIED);
      }
      return replies.remove();
    }

    @Override
    public LocalTurnGateway.Stream subscribe(
        UUID turnId, UUID executionId, String epoch, long cursor) {
      openCount++;
      openCursor = cursor;
      return new LocalTurnGateway.Stream() {
        private int eventIndex;

        @Override
        public Event read() {
          return events.get(eventIndex++);
        }

        @Override
        public void acknowledge(long ackCursor) throws IOException {
          if (failNextAck) {
            failNextAck = false;
            throw new IOException("event was committed before acknowledgement was lost");
          }
          acknowledgements.add(ackCursor);
          journal.order.add("ack:" + ackCursor);
        }

        @Override
        public void finish() {}

        @Override
        public void close() {}
      };
    }
  }

  private record Call(String requestId, Control control) {}
}
