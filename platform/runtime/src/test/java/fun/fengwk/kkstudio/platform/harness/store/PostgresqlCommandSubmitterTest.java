package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlCommandSubmitterTest {

  private static final UUID ACTOR = new UUID(1, 1);
  private static final UUID OTHER_ACTOR = new UUID(1, 2);
  private static final UUID KEY = new UUID(2, 1);

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        """
        insert into studio_user (id, username, password_hash, role)
        values (?, 'actor', 'x', 'USER'), (?, 'other-actor', 'x', 'USER')
        """,
        ACTOR,
        OTHER_ACTOR);
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, prep) -> null),
            () -> new CompactionConfig(20_000));
  }

  /**
   * Concurrent retries run preflight only once and read the same accepted command from PostgreSQL.
   */
  @Test
  void concurrentRetriesReplayOneAcceptanceAndRejectMismatchedActorOrDigest() throws Exception {
    var target = new AcceptCommandsTarget.Thread(seedThreadBaseline(store).threadId());
    var command = submit(target, "message", ACTOR);
    var preflightCalls = new AtomicInteger();
    AcceptancePreflight preflight =
        (session, commands, entries, settings) -> {
          preflightCalls.incrementAndGet();
          return commands;
        };
    var ready = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () -> {
                ready.await(10, TimeUnit.SECONDS);
                return runtime.acceptCommands(command, preflight);
              });
      var second =
          executor.submit(
              () -> {
                ready.await(10, TimeUnit.SECONDS);
                return runtime.acceptCommands(command, preflight);
              });
      AcceptedCommands a = first.get(10, TimeUnit.SECONDS);
      AcceptedCommands b = second.get(10, TimeUnit.SECONDS);
      assertTrue(a.replayed() ^ b.replayed());
      assertEquals(a.acceptedCommands(), b.acceptedCommands());
      assertEquals(ACTOR, b.acceptedCommands().getFirst().submittedBy());
    }
    assertReplayConflict(submit(target, "changed message", ACTOR), preflight);
    assertReplayConflict(submit(target, "message", OTHER_ACTOR), preflight);
    assertEquals(1, preflightCalls.get());
  }

  /** Initial Session creation also persists the Actor and checks it on replay. */
  @Test
  void newRootAcceptsAndReplaysOnlyForOriginalSubmitter() {
    var target =
        new AcceptCommandsTarget.NewRootSession(
            new UUID(3, 1), new UUID(3, 2), branchSettings(), false);
    var command = submit(target, "initial message", ACTOR);
    var accepted = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    var replay = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    assertTrue(replay.replayed());
    assertEquals(accepted.acceptedCommands(), replay.acceptedCommands());
    assertEquals(ACTOR, replay.acceptedCommands().getFirst().submittedBy());
    assertReplayConflict(
        submit(target, "initial message", OTHER_ACTOR), AcceptancePreflight.IDENTITY);
  }

  private void assertReplayConflict(AcceptCommandsCommand command, AcceptancePreflight preflight) {
    var conflict =
        assertThrows(DomainException.class, () -> runtime.acceptCommands(command, preflight));
    assertEquals(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(), conflict.reason());
  }

  private static AcceptCommandsCommand submit(
      AcceptCommandsTarget target, String text, UUID actor) {
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new AcceptCommandsCommand(
        target, List.of(new NewThreadCommand(new UserMessageCommandPayload(message), KEY)), actor);
  }
}
