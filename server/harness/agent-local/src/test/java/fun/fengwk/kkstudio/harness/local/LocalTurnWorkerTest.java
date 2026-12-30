package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.work.WorkState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Abort;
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
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

class LocalTurnWorkerTest {

  private static final Long ENVIRONMENT_ID = id(201);
  private static final Long TURN_ID = id(202);
  private static final Long EXECUTION_ID = id(203);
  private static final String EPOCH = "2af6949b-d318-4bef-982d-53708583a6f8";
  private static final UUID ORIGINAL_INSTANCE =
      UUID.fromString("00640457-7011-4962-af4a-836c01589d62");
  private static final UUID ORIGINAL_GENERATION =
      UUID.fromString("d14aa232-4a95-4a2a-bf6d-4570cb5f258e");
  private static final Authorization AUTHORIZATION =
      new Authorization(
          EXECUTION_ID, id(2201), ORIGINAL_INSTANCE, ORIGINAL_GENERATION, 1_700_000_000_000L, true);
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
  private static final ProcessorLeaseConfig DEFAULT_LEASE =
      new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10));

  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
  private final ExecutorService heartbeatExecutor = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void tearDown() {
    scheduler.shutdownNow();
    heartbeatExecutor.shutdownNow();
  }

  @Test
  void sendsPendingNativeJobStopOnceAndReplacementDoesNotResendUnknownDelivery() {
    var journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    journal.jobStop = new LocalTurnWorker.JobStop("native/a", "stable-request");
    var first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.RUNNING, EPOCH, 1));
    first.failNextJobStop = true;
    ClaimedWork firstClaim = claim();
    worker(first, journal, claimStore(firstClaim)).accept(firstClaim);
    assertEquals(1, first.count(LocalTurnGateway.StopJob.class));
    assertEquals("stable-request", first.controls.get(1).requestId());
    var replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.RUNNING, EPOCH, 1));
    ClaimedWork replacementClaim = claim();
    worker(replacement, journal, claimStore(replacementClaim)).accept(replacementClaim);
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
    ClaimedWork deliveredClaim = claim();
    worker(delivered, journal, claimStore(deliveredClaim)).accept(deliveredClaim);
    assertTrue(journal.order.contains("job-stop:accepted"));
    assertEquals(1, delivered.count(LocalTurnGateway.StopJob.class));
  }

  @Test
  void lostStartReplyIsReconciledByReplacementWorkerUsingOriginalAuthorization() {
    FakeJournal journal = new FakeJournal(launch(false, false, "", 0, false));
    FakeConnection first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.NOT_STARTED, "", 0));
    first.failNextStart = new IOException("START may have reached daemon");

    ClaimedWork firstClaim = claim();
    worker(first, journal, claimStore(firstClaim)).accept(firstClaim);

    assertEquals(1, first.count(Start.class));
    assertEquals(1, journal.yieldCount);
    assertEquals(List.of("prepare", "observe", "beforeStart", "yield:false:false"), journal.order);

    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.ACCEPTED, "", 0));
    ClaimedWork replacementClaim = claim();
    worker(replacement, journal, claimStore(replacementClaim)).accept(replacementClaim);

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
        new LocalTurnWorker.Steer("steer:2", new Input("insert this", List.of()), false);
    FakeConnection first = new FakeConnection(ORIGINAL_ROUTE);
    first.reply(snapshot(State.RUNNING, EPOCH, 1));
    first.failNextSteer = true;

    ClaimedWork firstClaim = claim();
    worker(first, journal, claimStore(firstClaim)).accept(firstClaim);
    assertEquals(List.of("prepare", "yield:false:false"), journal.order);
    journal.order.clear();
    journal.steer = new LocalTurnWorker.Steer("steer:2", new Input("insert this", List.of()), true);

    FakeConnection second = new FakeConnection(REPLACEMENT_ROUTE);
    second.reply(withTerminal(snapshot(State.LOGICAL_END, EPOCH, 2)));
    second.events.add(terminal(2));
    ClaimedWork secondClaim = claim();
    worker(second, journal, claimStore(secondClaim)).accept(secondClaim);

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
  void persistentDeliveryPendingNeverBlocksLogicalTerminationDrain() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    journal.steer = new LocalTurnWorker.Steer("steer:2", new Input("insert this", List.of()), true);
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(withTerminal(snapshot(State.LOGICAL_END, EPOCH, 2)));
    client.steerReply =
        new Snapshot(
            State.LOGICAL_END,
            History.COMPLETE,
            EPOCH,
            0,
            2,
            "DELIVERY_PENDING",
            "",
            "",
            "terminal",
            false,
            LocalTurnGateway.NoStart.UNSPECIFIED);
    client.events.add(terminal(2));

    ClaimedWork firstClaim = claim();
    worker(client, journal, claimStore(firstClaim)).accept(firstClaim);

    assertEquals(1, client.count(LocalTurnGateway.Steer.class));
    assertTrue(journal.logicalTerminalCommitted);
    assertTrue(journal.order.contains("observe"));
    assertTrue(journal.order.contains("commit:2"));
    assertEquals(1, journal.yieldCount);

    journal.steer = null;
    journal.order.clear();
    FakeConnection second = new FakeConnection(REPLACEMENT_ROUTE);
    second.reply(withTerminal(snapshot(State.LOGICAL_END, EPOCH, 2)));
    ClaimedWork secondClaim = claim();
    worker(second, journal, claimStore(secondClaim)).accept(secondClaim);

    assertEquals(0, second.count(LocalTurnGateway.Steer.class));
    assertEquals(List.of("prepare", "observe", "ack:2", "yield:false:false"), journal.order);
  }

  @Test
  void terminalAndExitAreCommittedAsIndependentFactsBeforeTheirAcknowledgements() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.LOGICAL_END, EPOCH, 1));
    client.events.add(terminal(1));

    ClaimedWork firstClaim = claim();
    worker(client, journal, claimStore(firstClaim)).accept(firstClaim);

    assertTrue(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
    assertEquals(
        List.of("prepare", "observe", "commit:1", "ack:1", "yield:true:false"), journal.order);
    assertEquals(0, client.openCursor);

    journal.order.clear();
    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.EXITED, EPOCH, 2));
    replacement.events.add(exit(2));
    ClaimedWork replacementClaim = claim();
    worker(replacement, journal, claimStore(replacementClaim)).accept(replacementClaim);

    assertTrue(journal.exitCommitted);
    assertEquals(
        List.of("prepare", "observe", "ack:1", "commit:2", "ack:2", "yield:true:false"),
        journal.order);
    assertEquals(1, replacement.openCursor);
    assertEquals(0, replacement.count(Start.class));
    assertEquals(AUTHORIZATION, ((Attach) replacement.controls.get(0).control()).authorization());
  }

  @Test
  void lostFenceDuringEventCommitDoesNotAcknowledgeOrYield() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    journal.loseFenceOnCommit = true;
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.events.add(terminal(1));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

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

    ClaimedWork unknownClaim = claim();
    worker(unknown, journal, claimStore(unknownClaim)).accept(unknownClaim);

    assertEquals(1, unknown.controls.size());
    assertTrue(unknown.controls.get(0).control() instanceof Attach);
    assertEquals(0, unknown.openCount);

    FakeConnection mismatch = new FakeConnection(ORIGINAL_ROUTE);
    mismatch.reply(snapshot(State.RUNNING, "23b1eccf-5d5a-4d70-9c7f-d69999496c02", 9));
    ClaimedWork mismatchClaim = claim();
    worker(mismatch, journal, claimStore(mismatchClaim)).accept(mismatchClaim);

    assertEquals(1, mismatch.controls.size());
    assertTrue(mismatch.controls.get(0).control() instanceof Attach);
    assertEquals(0, mismatch.openCount);
    assertEquals(4, ((Attach) mismatch.controls.get(0).control()).cursor());
  }

  @ParameterizedTest
  @ValueSource(longs = {2, 4})
  void rejectsAnEntireBatchWithARepeatedOrSkippedCursor(long exitCursor) {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    FakeConnection client = new FakeConnection(REPLACEMENT_ROUTE);
    client.reply(withAckedCursor(snapshot(State.EXITED, EPOCH, 4), 1));
    client.events.add(terminal(2));
    client.events.add(exit(exitCursor));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertEquals(1, client.openCount);
    assertEquals(1, client.openCursor);
    assertEquals(List.of("prepare", "observe", "yield:false:false"), journal.order);
    assertTrue(client.acknowledgements.isEmpty());
  }

  @Test
  void trimmedHistoryWithMatchingEpochAndNewerTailIsObservedWithoutReplay() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
    FakeConnection client = new FakeConnection(REPLACEMENT_ROUTE);
    client.reply(
        new Snapshot(
            State.RUNNING,
            History.TRIMMED,
            EPOCH,
            1,
            4,
            "",
            "",
            "",
            null,
            false,
            LocalTurnGateway.NoStart.UNSPECIFIED));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertEquals(List.of("prepare", "observe", "yield:false:false"), journal.order);
    assertEquals(0, client.openCount);
  }

  @Test
  void stopAttachesBeforeAbortAndAbortReceiptDoesNotSettleExit() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, true));
    FakeConnection client = new FakeConnection(REPLACEMENT_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.reply(snapshot(State.RUNNING, EPOCH, 1));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertTrue(client.controls.get(0).control() instanceof Attach);
    assertTrue(client.controls.get(1).control() instanceof Abort);
    assertEquals("abort:" + EXECUTION_ID, client.controls.get(1).requestId());
    assertFalse(journal.logicalTerminalCommitted);
    assertFalse(journal.exitCommitted);
  }

  @Test
  void healthyLiveExecutionWithoutNewEvidenceDoesNotCountAsProgress() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 0));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertEquals(List.of("prepare", "observe", "yield:false:true"), journal.order);
  }

  @Test
  void committedEventStillCountsAsProgressWhenAcknowledgementIsLost() {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    client.events.add(terminal(1));
    client.failNextAck = true;

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertTrue(journal.logicalTerminalCommitted);
    assertEquals(List.of("prepare", "observe", "commit:1", "yield:true:false"), journal.order);
  }

  @Test
  void unknownAnswerUsesOnlyReceiptLookupAfterStopEvenWithoutQuestionInSnapshot() {
    var answer = new LocalTurnWorker.Answer(UUID.randomUUID(), "question", "{}", true);
    LocalTurnWorker.Launch launch =
        new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, false, EPOCH, 0, true, answer, false);
    FakeJournal journal = new FakeJournal(launch);
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 0));
    client.reply(snapshot(State.RUNNING, EPOCH, 0));
    client.reply(snapshot(State.RUNNING, EPOCH, 0));

    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertTrue(client.controls.get(1).control() instanceof Abort);
    var answerControl = (LocalTurnGateway.Answer) client.controls.get(2).control();
    assertTrue(answerControl.receiptOnly());
    assertEquals(
        List.of("prepare", "observe", "beforeControl", "answer", "yield:true:false"),
        journal.order);
  }

  @Test
  void deliversEveryRecordedDecisionInOneClaimAndKeepsAnUnsettledOneForTheNext() {
    var launch =
        new LocalTurnWorker.Launch(AUTHORIZATION, PLAN, true, false, EPOCH, 0, false, null, true);
    FakeJournal journal = new FakeJournal(launch);
    journal.decisions.add(new LocalTurnWorker.Decision("approval-1", true, ""));
    journal.decisions.add(new LocalTurnWorker.Decision("approval-2", false, "not here"));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    for (int reply = 0; reply < 3; reply++) {
      client.reply(snapshot(State.RUNNING, EPOCH, 0));
    }
    ClaimedWork claim = claim();
    worker(client, journal, claimStore(claim)).accept(claim);

    assertEquals(
        List.of(
            new LocalTurnGateway.Approve("approval-1", true, ""),
            new LocalTurnGateway.Approve("approval-2", false, "not here")),
        client.controls.stream()
            .map(Call::control)
            .filter(LocalTurnGateway.Approve.class::isInstance)
            .toList());
    assertTrue(journal.decisions.isEmpty());

    FakeJournal unsettled = new FakeJournal(launch);
    unsettled.decisions.add(new LocalTurnWorker.Decision("approval-3", true, ""));
    unsettled.decisionSettled = false;
    FakeConnection retry = new FakeConnection(ORIGINAL_ROUTE);
    retry.reply(snapshot(State.RUNNING, EPOCH, 0));
    retry.reply(snapshot(State.RUNNING, EPOCH, 0));
    ClaimedWork next = claim();
    worker(retry, unsettled, claimStore(next)).accept(next);

    assertEquals(1, retry.count(LocalTurnGateway.Approve.class));
    assertEquals(1, unsettled.decisions.size());
  }

  @Test
  void offeredUnacceptedOriginalExecutionRequestsSealOnAttach() {
    FakeJournal journal = new FakeJournal(launch(false, true, "", 0, false));
    FakeConnection original = new FakeConnection(ORIGINAL_ROUTE);
    original.reply(snapshot(State.NOT_STARTED, "", 0));

    ClaimedWork originalClaim = claim();
    worker(original, journal, claimStore(originalClaim)).accept(originalClaim);

    assertTrue(((Attach) original.controls.get(0).control()).seal());

    FakeConnection replacement = new FakeConnection(REPLACEMENT_ROUTE);
    replacement.reply(snapshot(State.NOT_STARTED, "", 0));
    ClaimedWork replacementClaim = claim();
    worker(replacement, journal, claimStore(replacementClaim)).accept(replacementClaim);
    assertFalse(((Attach) replacement.controls.get(0).control()).seal());
  }

  @Test
  void duplicateClaimIsIgnoredAndSupersedingClaimAbandonsInFlightWorker() throws Exception {
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection connection = new FakeConnection(ORIGINAL_ROUTE);
    CountDownLatch firstBlocked = new CountDownLatch(1);
    CountDownLatch allowSecond = new CountDownLatch(1);
    AtomicInteger attachCalls = new AtomicInteger();
    connection.onAttach =
        () -> {
          if (attachCalls.incrementAndGet() == 1) {
            firstBlocked.countDown();
            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
          } else {
            assertTrue(allowSecond.await(5, TimeUnit.SECONDS));
          }
        };
    connection.reply(snapshot(State.RUNNING, EPOCH, 0));
    connection.reply(snapshot(State.RUNNING, EPOCH, 0));

    ClaimedWork firstClaim = claim();
    FakeClaimStore claimStore = claimStore(firstClaim);
    LocalTurnWorker worker = worker(connection, journal, claimStore, DEFAULT_LEASE);

    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      Future<?> firstRun = pool.submit(() -> worker.accept(firstClaim));
      assertTrue(firstBlocked.await(5, TimeUnit.SECONDS));

      // Duplicate delivery of the exact same lease token must be ignored without abandoning.
      worker.accept(firstClaim);
      assertEquals(1, attachCalls.get());
      assertFalse(firstRun.isDone());

      // A newer valid claim supersedes and interrupts the first worker without yielding it.
      ClaimedWork secondClaim = claim();
      claimStore.ownedToken.set(secondClaim.leaseToken());
      allowSecond.countDown();
      worker.accept(secondClaim);
      firstRun.get(5, TimeUnit.SECONDS);

      assertEquals(2, attachCalls.get());
      assertEquals(1, journal.yieldCount);
    }
  }

  @Test
  void lostOwnershipBlocksEveryExternalControlAndDrainSideEffect() {
    // 1. Start blocked when claim is lost right after beforeStart.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(false, false, "", 0, false));
      journal.onBeforeStart = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.NOT_STARTED, "", 0));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.count(Start.class));
      assertEquals(0, journal.yieldCount);
    }
    // 2. StopJob blocked when claim is lost right after reserveJobStop.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
      journal.jobStop = new LocalTurnWorker.JobStop("native/a", "job-stop-1");
      journal.onReserveJobStop = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.count(LocalTurnGateway.StopJob.class));
      assertEquals(0, journal.yieldCount);
    }
    // 3. Steer blocked when claim is lost right after reserveSteer.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, false));
      journal.steer = new LocalTurnWorker.Steer("steer:1", new Input("hi", List.of()), false);
      journal.onReserveSteer = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.count(LocalTurnGateway.Steer.class));
      assertEquals(0, journal.yieldCount);
    }
    // 4. Abort blocked when claim is lost right after beforeControl.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 1, true));
      journal.onBeforeControl = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.count(Abort.class));
      assertEquals(0, journal.yieldCount);
    }
    // 5. Answer (receiptOnly) blocked when claim is lost before Answer exchange.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      var answer = new LocalTurnWorker.Answer(UUID.randomUUID(), "q-1", "{}", true);
      FakeJournal journal =
          new FakeJournal(
              new LocalTurnWorker.Launch(
                  AUTHORIZATION, PLAN, true, false, EPOCH, 1, false, answer, false));
      journal.onObserve = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.count(LocalTurnGateway.Answer.class));
      assertEquals(0, journal.yieldCount);
    }
    // 6. Drain subscribe & ack blocked when claim is lost before subscribe.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
      journal.onObserve = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      client.events.add(terminal(1));
      worker(client, journal, store).accept(claim);
      assertEquals(0, client.openCount);
      assertTrue(client.acknowledgements.isEmpty());
      assertEquals(0, journal.yieldCount);
    }
    // 7. Post-commit ack blocked when claim is lost right after commitEvents.
    {
      ClaimedWork claim = claim();
      FakeClaimStore store = claimStore(claim);
      FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
      journal.onAfterCommit = () -> store.ownedToken.set(null);
      FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
      client.reply(snapshot(State.RUNNING, EPOCH, 1));
      client.events.add(terminal(1));
      worker(client, journal, store).accept(claim);
      assertTrue(journal.logicalTerminalCommitted);
      assertTrue(client.acknowledgements.isEmpty());
      assertEquals(0, journal.yieldCount);
    }
  }

  @Test
  void heartbeatRenewsDuringSlowRpcAndRenewalFailureAbandonsExecution() throws Exception {
    ClaimedWork claim = claim();
    FakeClaimStore store = claimStore(claim);
    CountDownLatch twoRenewals = new CountDownLatch(2);
    CountDownLatch attachEntered = new CountDownLatch(1);
    store.onRenew =
        () -> {
          twoRenewals.countDown();
          if (store.renewCount.get() >= 3) {
            store.ownedToken.set(null);
            throw new IllegalArgumentException("lease lost");
          }
        };

    FakeJournal journal = new FakeJournal(launch(false, false, "", 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.NOT_STARTED, "", 0));
    client.onAttach =
        () -> {
          attachEntered.countDown();
          new CountDownLatch(1).await(10, TimeUnit.SECONDS);
        };

    ProcessorLeaseConfig fastLease =
        new ProcessorLeaseConfig(Duration.ofMillis(200), Duration.ofMillis(40));
    LocalTurnWorker worker = worker(client, journal, store, fastLease);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<?> running = pool.submit(() -> worker.accept(claim));
      assertTrue(attachEntered.await(5, TimeUnit.SECONDS));
      assertTrue(twoRenewals.await(5, TimeUnit.SECONDS));
      // The 3rd renewal fails ownership and interrupts the blocked Attach RPC.
      running.get(5, TimeUnit.SECONDS);
      assertEquals(0, client.count(Start.class));
      assertEquals(0, journal.yieldCount);
      assertTrue(store.renewCount.get() >= 3);
    }
  }

  @Test
  void handoverClosesActiveStreamReleasesClaimWithoutYieldAndRejectsLateClaims() throws Exception {
    ClaimedWork claim = claim();
    FakeClaimStore store = claimStore(claim);
    FakeJournal journal = new FakeJournal(launch(true, false, EPOCH, 0, false));
    FakeConnection client = new FakeConnection(ORIGINAL_ROUTE);
    client.reply(snapshot(State.RUNNING, EPOCH, 1));
    CountDownLatch readEntered = new CountDownLatch(1);
    AtomicBoolean streamClosed = new AtomicBoolean();
    client.blockingStream = true;
    client.onStreamRead =
        () -> {
          readEntered.countDown();
          while (!streamClosed.get()) {
            try {
              Thread.sleep(20);
            } catch (InterruptedException interrupted) {
              throw new IOException("interrupted during stream read", interrupted);
            }
          }
          throw new IOException("stream closed by handover");
        };
    client.onStreamClose = () -> streamClosed.set(true);

    LocalTurnWorker worker = worker(client, journal, store, DEFAULT_LEASE);
    LocalAgentDriver driver = new LocalAgentDriver(worker);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<?> running = pool.submit(() -> worker.accept(claim));
      assertTrue(readEntered.await(5, TimeUnit.SECONDS));

      driver.handoverWork();

      running.get(5, TimeUnit.SECONDS);
      assertTrue(streamClosed.get());
      assertTrue(store.releasedTokens.contains(claim.leaseToken()));
      assertEquals(0, journal.yieldCount);
      assertTrue(client.acknowledgements.isEmpty());
    }

    // Late claim arriving after handover is not executed and is immediately released.
    ClaimedWork lateClaim = claim();
    store.ownedToken.set(lateClaim.leaseToken());
    worker.accept(lateClaim);
    assertEquals(1, client.controls.size());
    assertTrue(store.releasedTokens.contains(lateClaim.leaseToken()));
  }

  private static LocalTurnWorker.Launch launch(
      boolean accepted, boolean offered, String epoch, long cursor, boolean abort) {
    return new LocalTurnWorker.Launch(
        AUTHORIZATION, PLAN, accepted, offered, epoch, cursor, abort, null, false);
  }

  private LocalTurnWorker worker(
      FakeConnection connection, FakeJournal journal, FakeClaimStore claimStore) {
    return worker(connection, journal, claimStore, DEFAULT_LEASE);
  }

  private LocalTurnWorker worker(
      FakeConnection connection,
      FakeJournal journal,
      FakeClaimStore claimStore,
      ProcessorLeaseConfig config) {
    connection.journal = journal;
    LocalTurnGateway gateway =
        environmentId -> {
          assertEquals(ENVIRONMENT_ID, environmentId);
          return Optional.of(connection);
        };
    return new LocalTurnWorker(
        claimStore.harnessStore(), gateway, journal, () -> config, scheduler, heartbeatExecutor);
  }

  private static FakeClaimStore claimStore(ClaimedWork claim) {
    return new FakeClaimStore(claim.leaseToken());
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
    return new Event(TURN_ID, EPOCH, cursor, EventKind.TERMINAL, "{\"type\":\"ended\"}", false);
  }

  private static Event exit(long cursor) {
    return new Event(TURN_ID, EPOCH, cursor, EventKind.EXIT, "", true);
  }

  private static final class FakeClaimStore {
    private final AtomicReference<UUID> ownedToken;
    private final AtomicInteger renewCount = new AtomicInteger();
    private final List<UUID> releasedTokens = new CopyOnWriteArrayList<>();
    private volatile Runnable onRenew = () -> {};

    private FakeClaimStore(UUID initialToken) {
      this.ownedToken = new AtomicReference<>(initialToken);
    }

    private HarnessStore harnessStore() {
      WorkStore workStore =
          (WorkStore)
              Proxy.newProxyInstance(
                  WorkStore.class.getClassLoader(),
                  new Class<?>[] {WorkStore.class},
                  (proxy, method, args) -> {
                    switch (method.getName()) {
                      case "lockClaimed" -> {
                        ClaimedWork c = (ClaimedWork) args[0];
                        UUID current = ownedToken.get();
                        if (current != null && current.equals(c.leaseToken())) {
                          Instant now = Instant.parse("2026-01-01T00:00:00Z");
                          return Optional.of(
                              Work.from(
                                  c.target(),
                                  WorkState.initial(now, c.requiredEnvironmentId().value())
                                      .claim(now, current, c.leaseUntil())));
                        }
                        return Optional.empty();
                      }
                      case "renew" -> {
                        ClaimedWork c = (ClaimedWork) args[0];
                        UUID current = ownedToken.get();
                        if (current == null || !current.equals(c.leaseToken())) {
                          throw new IllegalArgumentException("lease token mismatch");
                        }
                        renewCount.incrementAndGet();
                        onRenew.run();
                        return true;
                      }
                      case "release" -> {
                        ClaimedWork c = (ClaimedWork) args[0];
                        if (ownedToken.compareAndSet(c.leaseToken(), null)) {
                          releasedTokens.add(c.leaseToken());
                          return true;
                        }
                        return false;
                      }
                      default -> throw new AssertionError("Unexpected WorkStore call: " + method);
                    }
                  });
      HarnessStore.Transaction tx =
          (HarnessStore.Transaction)
              Proxy.newProxyInstance(
                  HarnessStore.Transaction.class.getClassLoader(),
                  new Class<?>[] {HarnessStore.Transaction.class},
                  (proxy, method, args) -> {
                    if ("work".equals(method.getName())) {
                      return workStore;
                    }
                    throw new AssertionError("Unexpected Transaction call: " + method);
                  });
      return (HarnessStore)
          Proxy.newProxyInstance(
              HarnessStore.class.getClassLoader(),
              new Class<?>[] {HarnessStore.class},
              (proxy, method, args) -> {
                if ("transaction".equals(method.getName())) {
                  @SuppressWarnings("unchecked")
                  Function<HarnessStore.Transaction, Object> callback =
                      (Function<HarnessStore.Transaction, Object>) args[0];
                  return callback.apply(tx);
                }
                throw new AssertionError("Unexpected HarnessStore call: " + method);
              });
    }
  }

  @FunctionalInterface
  private interface InterruptibleAction {
    void run() throws InterruptedException;
  }

  @FunctionalInterface
  private interface IoAction {
    void run() throws IOException;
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
    private final ArrayDeque<LocalTurnWorker.Decision> decisions = new ArrayDeque<>();
    private boolean decisionSettled = true;
    private Runnable onBeforeStart = () -> {};
    private Runnable onBeforeControl = () -> {};
    private Runnable onReserveJobStop = () -> {};
    private Runnable onReserveSteer = () -> {};
    private Runnable onObserve = () -> {};
    private Runnable onAfterCommit = () -> {};

    @Override
    public LocalTurnWorker.Decision nextDecision(ClaimedWork claim, Route route) {
      return decisions.peek();
    }

    @Override
    public boolean recordDecision(
        ClaimedWork claim, Route route, LocalTurnWorker.Decision decision, Snapshot reply) {
      order.add("decision:" + decision.approvalId() + ":" + decisionSettled);
      if (decisionSettled) {
        decisions.remove(decision);
      }
      return decisionSettled;
    }

    @Override
    public LocalTurnWorker.JobStop reserveJobStop(ClaimedWork claim, Route route) {
      var stop = jobStop;
      jobStop = null;
      onReserveJobStop.run();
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
      onBeforeStart.run();
    }

    @Override
    public void beforeControl(ClaimedWork claim, Route route, LocalTurnWorker.Answer answer) {
      order.add("beforeControl");
      onBeforeControl.run();
    }

    @Override
    public boolean observe(ClaimedWork claim, Route route, Snapshot snapshot) {
      order.add("observe");
      onObserve.run();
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
      onReserveSteer.run();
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
                launch.answer(),
                launch.approvals());
        order.set(order.size() - 1, "commit:" + event.cursor());
      }
      onAfterCommit.run();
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
    private final List<Call> controls = new CopyOnWriteArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private final List<Long> acknowledgements = new CopyOnWriteArrayList<>();
    private IOException failNextStart;
    private boolean failNextSteer;
    private Snapshot steerReply;
    private boolean failNextJobStop;
    private boolean failNextAck;
    private boolean blockingStream;
    private InterruptibleAction onAttach = () -> {};
    private IoAction onStreamRead = () -> {};
    private Runnable onStreamClose = () -> {};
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
    public Snapshot exchange(Long runId, String requestId, Long executionId, Control control)
        throws IOException, InterruptedException {
      controls.add(new Call(requestId, control));
      if (control instanceof Attach) {
        onAttach.run();
      }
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
      if (control instanceof LocalTurnGateway.Steer && steerReply != null) {
        return steerReply;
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
        Long runId, Long executionId, String epoch, long cursor) {
      openCount++;
      openCursor = cursor;
      return new LocalTurnGateway.Stream() {
        private int eventIndex;

        @Override
        public Event read() throws IOException {
          if (blockingStream) {
            onStreamRead.run();
          }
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
        public void close() {
          onStreamClose.run();
        }
      };
    }
  }

  private record Call(String requestId, Control control) {}
}
