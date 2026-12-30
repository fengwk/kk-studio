package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;

import java.time.Duration;
import java.util.List;

class LocalResultReplayPostgresqlTest {
  @Test
  void resultIdentityAndCheckpointCommitTogetherAndSurviveFrameReplay() {
    var store = resetStore();
    var environment = EnvironmentId.of(id(601));
    seedEnvironment(environment.value());
    Long run = id(602);
    var seed = seedLocalLaunch(store, environment, run);
    var node = key(603);
    var route = new Route(environment.value(), key(604), key(605));
    connectEnvironment(environment, node, route.instance(), route.generation());
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            mock(PostgresqlLocalTurnJournal.Preparation.class),
            () -> mock(DriverRegistry.class));
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(LocalTurnWorker.TYPE, key(606), Duration.ofMinutes(2), node)
                    .orElseThrow());
    var stale =
        new ClaimedWork(
            claim.target(), claim.claimedWakeVersion(), key(607), claim.leaseUntil(), environment);
    var batch =
        List.of(
            event(
                run,
                1,
                """
            {"type":"session","streamEpoch":"e","seq":1,"nativeSessionId":"native",
             "capabilities":{"answer":false,"approve":false,"steer":true,"stopJob":false}}
            """),
            event(
                run,
                2,
                """
            {"type":"tool","streamEpoch":"e","seq":2,"step":1,"callId":"native-call",
             "tool":"fixture","state":"ended","action":{"kind":"other","target":"fixture"},
             "input":"{}","result":"ok","output":{"text":"ok","images":0,"bytes":2,"truncated":false}}
            """),
            event(
                run,
                3,
                """
            {"type":"step","streamEpoch":"e","seq":3,"step":1,"continues":true}
            """));

    assertThrows(ClaimLostSignal.class, () -> journal.commitEvents(stale, route, batch));
    store.transaction(
        tx -> {
          var execution = privateStore(tx).find(run).orElseThrow();
          assertEquals(0, execution.cursor());
          assertFalse(
              HarnessJson.STRICT_DECIMAL.readTree(execution.journal()).has("toolResultIds"));
          assertEquals(
              seed.start(), tx.threads().find(seed.threadId()).orElseThrow().headEntryId());
          return null;
        });

    journal.commitEvents(claim, route, batch);
    var committed = store.transaction(tx -> privateStore(tx).find(run).orElseThrow());
    var resultId =
        HarnessJson.STRICT_DECIMAL
            .readTree(committed.journal())
            .at("/toolResultIds/2:e/native-call");
    assertTrue(resultId.isString());
    // The transport cursor advances, but the bridge replays a previously committed step.
    journal.commitEvents(claim, route, List.of(event(run, 4, batch.getLast().json())));
    store.transaction(
        tx -> {
          var replay = privateStore(tx).find(run).orElseThrow();
          assertEquals(4, replay.cursor());
          assertEquals(committed.journal(), replay.journal());
          var head = tx.threads().find(seed.threadId()).orElseThrow().headEntryId();
          var ids =
              tx.entries().loadPath(head).entries().stream()
                  .map(Entry::payload)
                  .filter(MessagePayload.class::isInstance)
                  .map(MessagePayload.class::cast)
                  .filter(message -> message.toolResultMetadata() != null)
                  .map(message -> message.toolResultMetadata().invocationId().toString())
                  .toList();
          assertEquals(List.of(resultId.stringValue()), ids);
          return null;
        });
  }

  private static Event event(Long run, long cursor, String json) {
    return new Event(run, "e", cursor, EventKind.RECORD, json, false);
  }
}
