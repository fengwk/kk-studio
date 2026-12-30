package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.*;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.*;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.work.*;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

class LocalJobStopWorkerPostgresqlTest {
  @ParameterizedTest
  @ValueSource(strings = {"accepted", "rejected", "unknown"})
  void persistsControlsAcrossWorkerAndNodeReplacement(String outcome) throws Exception {
    var store = resetStore();
    var environment = EnvironmentId.of(nextTestId());
    seedEnvironment(environment.value());
    Long run = nextTestId();
    var seed = seedLocalTurn(store, environment, run);
    UUID node = UUID.randomUUID();
    var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(environment, node, route.instance(), route.generation());
    var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
    when(preparation.prepare(any(), any(), any(), any(), any()))
        .thenAnswer(
            call ->
                new PostgresqlLocalTurnJournal.Prepared<>(
                    new PreparedPlan(
                        call.getArgument(1), new Input("fixture", List.of()), null, List.of()),
                    List.of()));
    when(preparation.authorizedReferences(any(), any())).thenReturn(true);
    var registry = new DriverRegistry(new FakeAgentDriver("builtin"));
    var journal =
        new PostgresqlLocalTurnJournal(store, node, ignored -> {}, preparation, () -> registry);
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    assertNotNull(journal.prepare(claim, route));
    var running =
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            "e",
            2,
            2,
            "",
            "",
            "",
            null,
            false,
            NoStart.UNSPECIFIED);
    journal.observe(claim, route, running);
    journal.commitEvents(
        claim,
        route,
        List.of(
            new Event(
                run,
                "e",
                1,
                EventKind.RECORD,
                "{\"type\":\"session\",\"streamEpoch\":\"e\",\"seq\":1,\"nativeSessionId\":\"native\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":true}}",
                false),
            new Event(
                run,
                "e",
                2,
                EventKind.RECORD,
                "{\"type\":\"job\",\"streamEpoch\":\"e\",\"seq\":2,\"job\":{\"jobId\":\"native/one\",\"kind\":\"SUBAGENT\",\"status\":\"RUNNING\",\"title\":\"Task\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}}",
                false)));
    journal.yield(claim, true, true);
    var driver = new LocalAgentDriver(mock(LocalTurnWorker.class));
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(driver, new FakeAgentDriver("builtin")),
            () -> new CompactionConfig(1024));
    var identity = runtime.findActiveTurn(seed.threadId()).orElseThrow();
    runtime.cancelJob(
        seed.threadId(), JobSource.NATIVE, "native/one", identity.actorId(), identity.controlId());
    runtime.cancelJob(
        seed.threadId(), JobSource.NATIVE, "native/one", identity.actorId(), identity.controlId());
    // Move the Work before sending: a new node must find the persisted PENDING request.
    UUID replacement = UUID.randomUUID();
    connectEnvironment(environment, replacement, route.instance(), route.generation());
    var replacementJournal =
        new PostgresqlLocalTurnJournal(
            store, replacement, ignored -> {}, preparation, () -> registry);
    var connection = mock(Connection.class);
    when(connection.route()).thenReturn(route);
    var attempts = new AtomicInteger();
    var requestIds = new ArrayList<String>();
    when(connection.exchange(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              if (!(call.getArgument(3) instanceof StopJob stop)) {
                return running;
              }
              assertEquals("native/one", stop.jobId());
              requestIds.add(call.getArgument(1));
              attempts.incrementAndGet();
              if (outcome.equals("unknown")) {
                throw new IOException("lost native receipt");
              }
              return new Snapshot(
                  State.RUNNING,
                  History.COMPLETE,
                  "e",
                  2,
                  2,
                  "",
                  "{\"kind\":\"" + outcome + "\"}",
                  "",
                  null,
                  false,
                  NoStart.UNSPECIFIED);
            });
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      var lease = new ProcessorLeaseConfig(Duration.ofSeconds(30), Duration.ofSeconds(10));
      var worker =
          new LocalTurnWorker(
              store,
              ignored -> Optional.of(connection),
              replacementJournal,
              () -> lease,
              scheduler,
              Runnable::run);
      var next =
          store.transaction(
              tx ->
                  tx.work()
                      .claimNext(
                          LocalTurnWorker.TYPE,
                          UUID.randomUUID(),
                          Duration.ofMinutes(2),
                          replacement)
                      .orElseThrow());
      worker.accept(next);
      assertEquals(1, attempts.get());
      assertEquals(
          outcome.equals("rejected") ? JobStatus.RUNNING : JobStatus.STOPPING,
          runtime.getThreadSnapshot(seed.threadId()).jobs().getFirst().status());
      // A replacement Worker must not resend SENT or UNKNOWN controls. A definite rejection is
      // retryable.
      if (outcome.equals("rejected")) {
        runtime.cancelJob(
            seed.threadId(),
            JobSource.NATIVE,
            "native/one",
            identity.actorId(),
            identity.controlId());
      } else {
        store.transaction(
            tx -> {
              tx.threads().lock(seed.threadId()).orElseThrow();
              privateStore(tx).lock(run).orElseThrow();
              tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, run), environment);
              return null;
            });
      }
      var secondJournal =
          new PostgresqlLocalTurnJournal(
              store, replacement, ignored -> {}, preparation, () -> registry);
      var secondClaim =
          store.transaction(
              tx ->
                  tx.work()
                      .claimNext(
                          LocalTurnWorker.TYPE,
                          UUID.randomUUID(),
                          Duration.ofMinutes(2),
                          replacement)
                      .orElseThrow());
      new LocalTurnWorker(
              store,
              ignored -> Optional.of(connection),
              secondJournal,
              () -> lease,
              scheduler,
              Runnable::run)
          .accept(secondClaim);
    } finally {
      scheduler.shutdownNow();
    }
    assertEquals(outcome.equals("rejected") ? 2 : 1, attempts.get());
    if (outcome.equals("rejected")) {
      assertNotEquals(requestIds.get(0), requestIds.get(1));
    }
  }
}
