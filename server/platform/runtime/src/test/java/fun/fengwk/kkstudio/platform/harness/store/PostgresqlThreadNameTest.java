package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.appendClosedInputTurn;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.List;
import java.util.UUID;

/** 真实 PG 验证 execution branch 上的 command 重放及名称冲突零写入。 */
class PostgresqlThreadNameTest {
  private static final Long ACTOR = TestIds.id(40000L + 1);

  @Test
  void nameConflictHasNoWrites() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into user_account (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    var baseline = seedThreadBaseline(store);
    var runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
    Long createdId = nextFixtureId();
    Long cut = appendClosedInputTurn(store, baseline);
    runtime.createExecutionBranch(
        baseline.threadId(),
        cut,
        null,
        createdId,
        "branch",
        opening("branch"),
        AcceptancePreflight.IDENTITY);
    Long rejectedId = nextFixtureId();
    var conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createExecutionBranch(
                    baseline.threadId(),
                    cut,
                    null,
                    rejectedId,
                    "branch",
                    opening("rejected"),
                    AcceptancePreflight.IDENTITY));
    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals(HarnessConflictReason.THREAD_NAME_CONFLICT.name(), conflict.reason());
    assertTrue(
        Boolean.TRUE.equals(store.transaction(tx -> tx.threads().find(rejectedId)).isEmpty()));
    assertTrue(
        Boolean.TRUE.equals(
            store.transaction(tx -> loadCommandsByThread(tx, rejectedId)).isEmpty()));
    assertTrue(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.THREAD, rejectedId)))
            .isEmpty());
    assertEquals(
        2, store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).size());
  }

  private static OpeningTurn opening(String text) {
    var agent = new TurnIdentity.AgentRef(TestIds.id(40000L + 2), ACTOR, "builtin");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        UUID.randomUUID(),
        null,
        message,
        agent,
        new TurnIdentity.Placement(TestIds.id(40003), TestIds.id(998), "/test"),
        TestIds.id(999));
  }
}
