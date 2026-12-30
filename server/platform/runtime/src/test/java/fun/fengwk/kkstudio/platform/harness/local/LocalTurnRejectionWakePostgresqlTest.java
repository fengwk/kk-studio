package fun.fengwk.kkstudio.platform.harness.local;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.connectEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.localPreparation;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalLaunch;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.Seed;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A Local turn rejected before launch must still drive queued input and the waiting parent. */
class LocalTurnRejectionWakePostgresqlTest {
  private final UUID node = UUID.randomUUID();
  private final Long run = nextTestId();
  private HarnessStore store;
  private EnvironmentId environment;
  private Seed child;
  private Long parentThread;

  @ParameterizedTest
  @ValueSource(strings = {"LOCAL_HANDOFF_UNAVAILABLE", "LOCAL_INPUT_AUTHORIZATION_CHANGED"})
  void queuedMessageStartsNextTurnAfterRejection(String code) {
    seed();
    queueNextMessage();

    reject(code);
    assertEquals(1, threadWork(child.threadId()));

    processChildThread();
    var next =
        store.readSnapshot(tx -> privateStore(tx).openExecutions(child.threadId()).getFirst());
    assertNotEquals(run, next.id());
    assertEquals(
        next.launchEntryId(),
        store.readSnapshot(
            tx -> tx.commands().find(child.threadId(), 2).orElseThrow().appliedEntryId()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"LOCAL_HANDOFF_UNAVAILABLE", "LOCAL_INPUT_AUTHORIZATION_CHANGED"})
  void waitingParentReceivesResultAfterRejection(String code) {
    seed();

    reject(code);
    assertEquals(1, threadWork(child.threadId()));

    processChildThread();
    var delivered = store.readSnapshot(tx -> tx.commands().listQueued(parentThread));
    assertEquals(1, delivered.size());
    var notification = (NotificationCommandPayload) delivered.getFirst().payload();
    assertEquals(JobStatus.FAILED, notification.notification().job().status());
    assertEquals(child.threadId(), notification.notification().job().childThreadId());
    assertEquals(1, threadWork(parentThread));
  }

  /** Local child turn with an applied source prompt that a builtin parent is waiting for. */
  private void seed() {
    store = resetStore();
    environment = EnvironmentId.of(nextTestId());
    seedEnvironment(environment.value());
    child = seedLocalLaunch(store, environment, run);
    parentThread = seedThreadBaseline(store).threadId();
    jdbc()
        .update(
            "update harness_thread set kind = 'SUBAGENT', request_hash = null, parent_thread_id = ?, root_thread_id = ?,"
                + " next_command_sequence = 2 where id = ?",
            parentThread,
            parentThread,
            child.threadId());
    store.transaction(
        tx -> {
          tx.threads().lock(child.threadId()).orElseThrow();
          var source =
              command(1, new UserMessageCommandPayload(AgentMessage.user("prompt")), tx.now());
          tx.commands().insert(List.of(source));
          tx.commands().update(List.of(source.markApplied(child.start())));
          tx.joins()
              .insert(
                  new ThreadJoin(
                      nextTestId(),
                      parentThread,
                      child.threadId(),
                      1,
                      null,
                      0,
                      null,
                      null,
                      null,
                      tx.now(),
                      tx.now(),
                      JoinDelivery.NOTIFY_PARENT,
                      "delegated",
                      null));
          return null;
        });
  }

  private void queueNextMessage() {
    String preparation =
        HarnessJson.STRICT_DECIMAL.writeValueAsString(
            HarnessJson.canonicalTree(
                HarnessJson.STRICT_DECIMAL.readTree(localPreparation(environment))));
    store.transaction(
        tx -> {
          tx.threads().lock(child.threadId()).orElseThrow();
          var start =
              (NativeLaunchPayload) tx.entries().find(child.start()).orElseThrow().payload();
          tx.commands()
              .insert(
                  List.of(
                      command(
                          2,
                          new UserMessageCommandPayload(
                              AgentMessage.user("queued"),
                              start.identity(),
                              start.settings(),
                              preparation),
                          tx.now())));
          return null;
        });
    jdbc()
        .update(
            "update harness_thread set next_command_sequence = 3 where id = ?", child.threadId());
  }

  private ThreadCommand command(long sequence, UserMessageCommandPayload payload, Instant now) {
    return new ThreadCommand(
        child.threadId(),
        sequence,
        payload,
        UUID.randomUUID(),
        "0".repeat(64),
        null,
        null,
        null,
        now);
  }

  private void reject(String code) {
    Route route = new Route(environment.value(), UUID.randomUUID(), UUID.randomUUID());
    connectEnvironment(environment, node, route.instance(), route.generation());
    var preparation = mock(PostgresqlLocalTurnJournal.Preparation.class);
    if (code.equals("LOCAL_INPUT_AUTHORIZATION_CHANGED")) {
      when(preparation.prepare(any(), any(), any(), any(), any()))
          .thenAnswer(
              call ->
                  new PostgresqlLocalTurnJournal.Prepared<>(
                      new PreparedPlan(call.getArgument(1), null, null, List.of()), List.of()));
      when(preparation.authorizedReferences(any(), any())).thenReturn(false);
    }
    var journal =
        new PostgresqlLocalTurnJournal(
            store,
            node,
            ignored -> {},
            preparation,
            () -> new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))));
    ClaimedWork claim = claim(LocalTurnWorker.TYPE);

    assertNull(journal.prepare(claim, route));
    assertEquals(
        code,
        jdbc()
            .queryForObject(
                "select payload #>> '{error,code}' from harness_entry where kind = 'NATIVE_TERMINAL'",
                String.class));
    assertEquals(
        0,
        jdbc()
            .queryForObject(
                "select count(*) from harness_entry where kind in ('TURN_START', 'TURN_END', 'ASSISTANT_ERROR')",
                Integer.class)
            .intValue());
    journal.yield(claim, false, false);
    assertEquals(
        0,
        store.<Integer>readSnapshot(
            tx -> privateStore(tx).openExecutions(child.threadId()).size()));
  }

  private void processChildThread() {
    var claim = claim(WorkTargetType.THREAD);
    assertEquals(child.threadId(), claim.target().id());
    new ThreadProcessor(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            new ThreadProcessorConfig(() -> Duration.ofMillis(1), () -> new CompactionConfig(1024)))
        .process(claim);
  }

  private ClaimedWork claim(WorkTargetType type) {
    return store.transaction(
        tx ->
            tx.work()
                .claimNext(type, UUID.randomUUID(), Duration.ofMinutes(2), node)
                .orElseThrow());
  }

  private static int threadWork(Long threadId) {
    return jdbc()
        .queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId);
  }
}
