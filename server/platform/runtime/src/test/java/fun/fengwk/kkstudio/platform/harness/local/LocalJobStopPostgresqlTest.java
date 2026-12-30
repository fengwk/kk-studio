package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.*;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.*;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class LocalJobStopPostgresqlTest {
  @Test
  void persistsStopRequestsAndNeverResendsUncertainControls() {
    var store = resetStore();
    var environment = EnvironmentId.of(nextTestId());
    seedEnvironment(environment.value());
    Long runId = nextTestId();
    var seed = seedLocalTurn(store, environment, runId);
    UUID node = UUID.randomUUID();
    var route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(environment, node, route.instance(), route.generation());
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            mock(PostgresqlLocalTurnJournal.Preparation.class),
            () -> new DriverRegistry(new FakeAgentDriver("local")));
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          privateStore(tx).lock(runId).orElseThrow();
          privateStore(tx).authorize(runId, route.instance(), route.generation());
          var data =
              (ObjectNode)
                  HarnessJson.STRICT_DECIMAL.readTree(
                      privateStore(tx).find(runId).orElseThrow().journal());
          data.withObjectProperty("jobStops").put("native/a", "PENDING");
          privateStore(tx).journal(runId, data.toString());
          tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, runId), environment);
          return null;
        });
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, UUID.randomUUID(), Duration.ofMinutes(2), node)
                    .orElseThrow());
    store.transaction(
        tx -> {
          ExecutionExitLedger.lockAncestorChain(tx, seed.threadId());
          ExecutionExitLedger.register(
              tx,
              runId,
              seed.threadId(),
              runId,
              1,
              claim.leaseToken(),
              ExecutionExitKind.LOCAL_EXECUTION,
              null,
              environment,
              seed.start());
          return null;
        });
    var stop = journal.reserveJobStop(claim, route);
    assertNotNull(stop);
    assertEquals("native/a", stop.jobId());
    assertNull(journal.reserveJobStop(claim, route));
    assertEquals(
        "UNKNOWN",
        store.transaction(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(runId).orElseThrow().journal())
                    .path("jobStops")
                    .path("native/a")
                    .asString()));
    journal.recordJobStop(claim, route, stop, reply("accepted"));
    assertNull(journal.reserveJobStop(claim, route));
    journal.recordJobStop(claim, route, stop, reply("rejected"));
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var local = privateStore(tx);
          var turn = local.lock(runId).orElseThrow();
          var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(turn.journal());
          assertFalse(data.path("jobStops").has("native/a"));
          data.withObjectProperty("jobStops").put("native/a", "PENDING");
          local.journal(runId, data.toString());
          return null;
        });
    var retry = journal.reserveJobStop(claim, route);
    assertNotNull(retry);
    assertNotEquals(stop.requestId(), retry.requestId());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void validatesNativeJobOwnershipCapabilitiesAndProjectsStoppingWithoutEndingItsSibling(
      boolean waiting) throws Exception {
    var store = resetStore();
    var env = EnvironmentId.of(nextTestId());
    seedEnvironment(env.value());
    Long run = nextTestId();
    var seed = seedLocalTurn(store, env, run);
    var driver = new LocalAgentDriver(mock(LocalTurnWorker.class));
    var runtime =
        new HarnessRuntime(
            store,
            new DriverRegistry(driver, new FakeAgentDriver("builtin")),
            () -> new CompactionConfig(1024));
    var identity = runtime.findActiveTurn(seed.threadId()).orElseThrow();
    var projector = new LocalStepProjector("claude");
    var cp =
        projector
            .apply(
                LocalStepCheckpoint.initial(),
                LocalStepProtocol.decode(
                    "{\"type\":\"session\",\"streamEpoch\":\"e\",\"seq\":1,\"nativeSessionId\":\"native\",\"capabilities\":{\"answer\":false,\"approve\":false,\"steer\":false,\"stopJob\":true}}"))
            .checkpoint();
    for (String id : List.of("one", "two")) {
      cp =
          projector
              .apply(
                  cp,
                  LocalStepProtocol.decode(
                      "{\"type\":\"job\",\"streamEpoch\":\"e\",\"seq\":"
                          + (id.equals("one") ? 2 : 3)
                          + ",\"job\":{\"jobId\":\""
                          + id
                          + "\",\"kind\":\"SUBAGENT\",\"status\":\"RUNNING\",\"title\":\"Task\",\"startedAt\":\"2026-01-01T00:00:00Z\",\"stoppable\":true}}"))
              .checkpoint();
    }
    var checkpointNode = cp.toJson();
    checkpointNode.put("waiting", waiting);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var row = privateStore(tx).lock(run).orElseThrow();
          var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(row.journal());
          data.set("checkpoint", checkpointNode);
          privateStore(tx).journal(run, data.toString());
          setNativeSessionId(tx, run, "native");
          return null;
        });
    var unsupported =
        assertThrows(
            DomainException.class,
            () ->
                runtime.cancelJob(
                    seed.threadId(),
                    JobSource.NATIVE,
                    "one",
                    identity.actorId(),
                    identity.controlId()));
    assertEquals("JOB_STOP_UNSUPPORTED", unsupported.reason());
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var row = privateStore(tx).lock(run).orElseThrow();
          var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(row.journal());
          data.withObjectProperty("sessionCapabilities").put("stopJob", true);
          var disabled = checkpointNode.deepCopy();
          disabled.put("waiting", waiting);
          for (var job : disabled.path("liveJobs")) {
            ((ObjectNode) job).put("stoppable", false);
          }
          data.set("checkpoint", disabled);
          privateStore(tx).journal(run, data.toString());
          return null;
        });
    assertEquals(
        "JOB_STOP_UNSUPPORTED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.cancelJob(
                        seed.threadId(),
                        JobSource.NATIVE,
                        "one",
                        identity.actorId(),
                        identity.controlId()))
            .reason());
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var row = privateStore(tx).lock(run).orElseThrow();
          var data = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(row.journal());
          data.set("checkpoint", checkpointNode);
          privateStore(tx).journal(run, data.toString());
          setNativeSessionId(tx, run, "native");
          return null;
        });
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                seed.threadId(), JobSource.NATIVE, "one", nextTestId(), identity.controlId()));
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                seed.threadId(), JobSource.NATIVE, "one", identity.actorId(), nextTestId()));
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                seed.threadId(),
                JobSource.NATIVE,
                "missing",
                identity.actorId(),
                identity.controlId()));
    var initial = runtime.getThreadSnapshot(seed.threadId());
    var sibling =
        initial.jobs().stream().filter(j -> j.jobId().equals("two")).findFirst().orElseThrow();
    assertTrue(sibling.stoppable());
    long initialVersion = initial.thread().version();
    runtime.cancelJob(
        seed.threadId(), JobSource.NATIVE, "one", identity.actorId(), identity.controlId());
    long stoppingVersion = runtime.getThreadSnapshot(seed.threadId()).thread().version();
    assertTrue(stoppingVersion > initialVersion);
    runtime.cancelJob(
        seed.threadId(), JobSource.NATIVE, "one", identity.actorId(), identity.controlId());
    assertEquals(stoppingVersion, runtime.getThreadSnapshot(seed.threadId()).thread().version());
    var jobs = runtime.getThreadSnapshot(seed.threadId()).jobs();
    var target = jobs.stream().filter(j -> j.jobId().equals("one")).findFirst().orElseThrow();
    assertEquals(JobStatus.STOPPING, target.status());
    assertFalse(target.stoppable());
    assertEquals(JobStatus.RUNNING, sibling.status());
    assertEquals(
        sibling, jobs.stream().filter(j -> j.jobId().equals("two")).findFirst().orElseThrow());
    try (var executor = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      var stopAll =
          executor.submit(
              () -> {
                start.await();
                runtime.stopRoot(seed.threadId());
                return null;
              });
      var stopOne =
          executor.submit(
              () -> {
                start.await();
                try {
                  runtime.cancelJob(
                      seed.threadId(),
                      JobSource.NATIVE,
                      "two",
                      identity.actorId(),
                      identity.controlId());
                } catch (DomainException stoppedFirst) {
                  assertEquals(DomainErrorCode.NOT_FOUND, stoppedFirst.code());
                  assertTrue(
                      runtime
                          .getThreadSnapshot(seed.threadId())
                          .thread()
                          .executionControl()
                          .isStopped());
                }
                return null;
              });
      start.countDown();
      stopAll.get(15, TimeUnit.SECONDS);
      stopOne.get(15, TimeUnit.SECONDS);
    }
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                seed.threadId(),
                JobSource.NATIVE,
                "one",
                identity.actorId(),
                identity.controlId()));
    boolean hasStops =
        store.transaction(
            tx ->
                HarnessJson.STRICT_DECIMAL
                    .readTree(privateStore(tx).find(run).orElseThrow().journal())
                    .has("jobStops"));
    assertFalse(hasStops);
  }

  private static Snapshot reply(String kind) {
    return new Snapshot(
        State.RUNNING,
        History.COMPLETE,
        "e",
        0,
        0,
        "",
        "{\"kind\":\"" + kind + "\"}",
        "",
        null,
        false,
        NoStart.UNSPECIFIED);
  }
}
