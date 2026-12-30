package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.threadState;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;

import java.util.List;
import java.util.UUID;

/** PG regression for revocation targeting after a model-free native terminal fact. */
class NativeTerminalRevocationPostgresTest {

  @Test
  void endedLaunchIsIdleUntilANewCommandQueues() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    Long ownerUser = nextFixtureId();
    Long oldActor = nextFixtureId();
    Long newActor = nextFixtureId();
    for (Long user : List.of(ownerUser, oldActor, newActor)) {
      jdbc.update(
          "insert into studio_user(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
          user,
          user.toString().replace("-", ""));
    }

    Long sessionId = nextFixtureId();
    Long threadId = nextFixtureId();
    Long rootId = nextFixtureId();
    Long launchId = nextFixtureId();
    Long terminalId = nextFixtureId();
    Long runId = nextFixtureId();
    Long oldControlId = nextFixtureId();
    Long newControlId = nextFixtureId();
    assertFalse(runId.equals(oldControlId));
    assertFalse(runId.equals(newControlId));
    assertFalse(oldControlId.equals(newControlId));

    var settings =
        new BranchSettings(
            nextFixtureId(), new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    var oldIdentity =
        new TurnIdentity(
            oldControlId,
            oldActor,
            nextFixtureId(),
            new TurnIdentity.AgentRef(settings.agentId(), ownerUser, "local"),
            null,
            List.of(),
            0);
    var newIdentity =
        new TurnIdentity(
            newControlId,
            newActor,
            nextFixtureId(),
            new TurnIdentity.AgentRef(settings.agentId(), ownerUser, "local"),
            null,
            List.of(),
            0);

    store.transaction(
        tx -> {
          var now = tx.now();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(new Entry(rootId, sessionId, null, new RootPayload(settings), now));
          tx.entries()
              .insert(
                  new Entry(
                      launchId,
                      sessionId,
                      rootId,
                      NativeLaunchPayload.execution(
                          oldIdentity, settings, threadId, List.of(AgentMessage.user("old input"))),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      terminalId,
                      sessionId,
                      launchId,
                      NativeTerminalPayload.execution(
                          oldIdentity,
                          threadId,
                          NativeTerminalStatus.FAILED,
                          new AssistantError("INVALID_PLAN", "rejected"),
                          List.of()),
                      now));
          var thread = threadState(threadId, sessionId, terminalId, 3, 0, now, now);
          tx.threads().insert(thread);
          return null;
        });

    var query =
        new HarnessRevocationQuery(
            JdbcClient.create(PostgresqlHarnessStoreFixture.dataSource()),
            new LiveJobThreads(List.of()));

    // An ended launch with nothing running or queued is idle, exactly like a closed turn.
    assertFalse(
        query.select(RevokedDependencies.account(oldActor, List.of())).roots().contains(threadId));

    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          2L,
                          new UserMessageCommandPayload(
                              AgentMessage.user("new queued input"), newIdentity, settings, null),
                          UUID.randomUUID(),
                          "0".repeat(64),
                          null,
                          null,
                          null,
                          tx.now())));
          return null;
        });

    // Once a new control target is queued after NATIVE_TERMINAL, revocation matches it via q, not
    // the terminal identity.
    assertTrue(
        query.select(RevokedDependencies.account(newActor, List.of())).roots().contains(threadId));
    // Old identity is fully exited and superseded by queued input: revoking it must not stop the
    // new message's thread.
    assertFalse(
        query.select(RevokedDependencies.account(oldActor, List.of())).roots().contains(threadId));
  }
}
