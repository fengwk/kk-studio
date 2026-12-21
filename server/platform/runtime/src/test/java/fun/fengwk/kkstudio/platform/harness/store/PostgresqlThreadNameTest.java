package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.RenameThreadCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.List;
import java.util.UUID;

/** 真实 PG 验证 execution branch 上的 command 重放及名称冲突零写入。 */
class PostgresqlThreadNameTest {
  private static final UUID ACTOR = new UUID(4, 1);

  @Test
  void commandReplayAfterRenameIsIdempotentAndNameConflictHasNoWrites() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    var baseline = seedThreadBaseline(store);
    var runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, prep) -> null),
            () -> new CompactionConfig(20_000));
    UUID createdId = UUID.randomUUID();
    UUID cut =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(baseline.threadId(), UUID.randomUUID(), 0)))
            .thread()
            .headEntryId();
    var created =
        runtime.createExecutionBranch(
            baseline.threadId(),
            cut,
            null,
            createdId,
            "branch",
            opening("branch"),
            AcceptancePreflight.IDENTITY);
    var command =
        new AcceptCommandsCommand(
            new AcceptCommandsTarget.Thread(createdId),
            List.of(
                new NewThreadCommand(
                    new UserMessageCommandPayload(AgentMessage.user("hello")), UUID.randomUUID())));
    var accepted = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    var renamed = runtime.renameThread(new RenameThreadCommand(createdId, "renamed"), null);
    var commandsAfterAcceptance = store.transaction(tx -> loadCommandsByThread(tx, createdId));
    var replay = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    assertTrue(replay.replayed());
    assertEquals(renamed, replay.thread());
    assertEquals(2, commandsAfterAcceptance.size());
    assertEquals(
        commandsAfterAcceptance, store.transaction(tx -> loadCommandsByThread(tx, createdId)));
    assertEquals(created.threadId(), accepted.thread().id());
    assertEquals(created.threadId(), renamed.id());
    UUID rejectedId = UUID.randomUUID();
    var conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createExecutionBranch(
                    baseline.threadId(),
                    cut,
                    null,
                    rejectedId,
                    "renamed",
                    opening("rejected"),
                    AcceptancePreflight.IDENTITY));
    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals(HarnessConflictReason.THREAD_NAME_CONFLICT.name(), conflict.reason());
    assertTrue(store.transaction(tx -> tx.threads().find(rejectedId)).isEmpty());
    assertTrue(store.transaction(tx -> loadCommandsByThread(tx, rejectedId)).isEmpty());
    assertTrue(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, rejectedId)))
            .isEmpty());
    assertEquals(
        2, store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).size());
  }

  private static OpeningTurn opening(String text) {
    var settings = branchSettings();
    var agent =
        new TurnIdentity.AgentSnapshot(new UUID(4, 2), ACTOR, "3", "builtin", settings, "{}");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        UUID.randomUUID(),
        null,
        message,
        agent,
        new TurnIdentity.Placement(new UUID(4, 3), "/test"),
        "test-grant");
  }
}
