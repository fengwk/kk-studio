package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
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
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.List;
import java.util.UUID;

/** 真实 PG 验证 execution branch 上的 command 重放及名称冲突零写入。 */
class PostgresqlThreadNameTest {
  private static final UUID ACTOR = new UUID(4, 1);

  @Test
  void nameConflictHasNoWrites() {
    var store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    var baseline = seedThreadBaseline(store);
    var runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, prep, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
    UUID createdId = UUID.randomUUID();
    UUID cut = appendClosedInputTurn(store, baseline);
    runtime.createExecutionBranch(
        baseline.threadId(),
        cut,
        null,
        createdId,
        "branch",
        opening("branch"),
        AcceptancePreflight.IDENTITY);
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
    var agent = new TurnIdentity.AgentRef(new UUID(4, 2), ACTOR, "builtin");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        UUID.randomUUID(),
        null,
        message,
        agent,
        new TurnIdentity.Placement(new UUID(4, 3), new UUID(0L, 998L), "/test"),
        new UUID(0L, 999L));
  }

  private static UUID appendClosedInputTurn(HarnessStore store, Baseline baseline) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          UUID startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      resolvedTurnStartPayload(baseline.threadId()),
                      T1));
          UUID userId = tx.nextId();
          tx.entries()
              .insert(new Entry(userId, baseline.sessionId(), startId, userMessagePayload(), T2));
          UUID assistantId = tx.nextId();
          tx.entries()
              .insert(new Entry(assistantId, baseline.sessionId(), userId, assistantPayload(), T3));
          UUID endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          startId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T4));
          tx.threads().update(thread.advanceHead(endId, T4));
          return endId;
        });
  }
}
