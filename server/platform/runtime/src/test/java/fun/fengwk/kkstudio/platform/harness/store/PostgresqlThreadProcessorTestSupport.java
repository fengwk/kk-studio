package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** PostgreSQL processor fixtures backed by the same explicit turn admission as production input. */
final class PostgresqlThreadProcessorTestSupport {

  private static final Long AGENT_ID = TestIds.id(1279919446674920000L + 1);

  record AdmittedRoot(
      Long sessionId,
      Long rootEntryId,
      Long threadId,
      Long turnStartEntryId,
      Long userEntryId,
      TurnIdentity identity) {}

  private PostgresqlThreadProcessorTestSupport() {}

  /** Creates an admitted turn, then leaves its durable start as a consumed historical fixture. */
  static AdmittedRoot seedAdmittedRoot(
      HarnessStore store, DriverRegistry registry, String admittedMessage) {
    HarnessRuntime runtime =
        new HarnessRuntime(store, registry, () -> new CompactionConfig(20_000));
    return seedAdmittedRoot(store, runtime, admittedMessage);
  }

  static AdmittedRoot seedAdmittedRoot(
      HarnessStore store, HarnessRuntime runtime, String admittedMessage) {
    var baseline = seedThreadBaseline(store);
    TurnIdentity identity =
        submitTurn(store, runtime, baseline.threadId(), baseline.rootEntryId(), admittedMessage);
    record TurnAndUser(Long turnStartId, Long userEntryId) {}
    TurnAndUser turn =
        store.transaction(
            tx -> {
              var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
              ThreadCommand accepted = tx.commands().listQueued(baseline.threadId()).getFirst();
              UserMessageCommandPayload user = (UserMessageCommandPayload) accepted.payload();
              Instant createdAt = tx.now();
              Long turnStartId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          turnStartId,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          resolvedTurnStart(baseline.threadId(), identity),
                          createdAt));
              Long userEntryId = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(
                          userEntryId,
                          baseline.sessionId(),
                          turnStartId,
                          new MessagePayload(user.message(), null, null),
                          createdAt));
              ThreadCommand command = tx.commands().loadQueued(baseline.threadId()).getFirst();
              tx.commands().update(List.of(command.markApplied(turnStartId)));
              tx.threads()
                  .update(
                      thread.advanceHeadAndInputThroughSequence(
                          userEntryId, command.sequence(), createdAt));
              tx.work().delete(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()));
              return new TurnAndUser(turnStartId, userEntryId);
            });
    Long turnStartEntryId = turn.turnStartId();
    return new AdmittedRoot(
        baseline.sessionId(),
        baseline.rootEntryId(),
        baseline.threadId(),
        turnStartEntryId,
        turn.userEntryId(),
        identity);
  }

  /** Closes the admitted fixture turn while retaining its durable identity in history. */
  static void closeAdmittedRoot(HarnessStore store, AdmittedRoot admitted) {
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(admitted.threadId()).orElseThrow();
          Instant now = tx.now();
          Long assistantId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      admitted.sessionId(),
                      thread.headEntryId(),
                      StoreTestSupport.assistantPayload(),
                      now));
          Long endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      admitted.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          admitted.turnStartEntryId(), TurnEndOutcome.COMPLETED, false, null),
                      now));
          tx.threads().update(thread.advanceHead(endId, now));
          return null;
        });
  }

  static ThreadCommand withPayload(ThreadCommand command, ThreadCommandPayload payload) {
    return new ThreadCommand(
        command.threadId(),
        command.sequence(),
        payload,
        command.idempotencyKey(),
        command.requestHash(),
        command.appliedEntryId(),
        command.stopRequestId(),
        command.cancelledAt(),
        command.createdAt(),
        command.submittedBy());
  }

  /** Aligns a fixture request spec with the candidate turn's owner-scoped model identity. */
  static ModelRequestSpec consistentRequest(EntryPath path, ModelRequestSpec base) {
    TurnStartPayload start = (TurnStartPayload) path.openTurnStart().orElseThrow().payload();
    if (start.settings().execution() == null) {
      return base;
    }
    TurnIdentity identity = start.identity();
    BuiltinExecution.Selection selection = BuiltinExecution.parse(start.settings().execution());
    ModelDescriptor descriptor = base.model();
    String encoded = selection.modelId().toString();
    return new ModelRequestSpec(
        base.providerType(),
        new ModelDescriptor(
            descriptor.providerRef(),
            encoded,
            descriptor.modelId(),
            descriptor.inputModalities(),
            descriptor.tools(),
            descriptor.reasoning(),
            descriptor.midConversationSystemMessages(),
            descriptor.messageLevelEffort()),
        base.variant(),
        base.outputTokens(),
        base.toolBindings(),
        base.subagentBindings(),
        base.groupExecution(),
        base.systemSections(),
        base.imageInputTier());
  }

  static TurnStartPayload resolvedTurnStart(Long ownerThreadId, TurnIdentity identity) {
    TurnStartPayload start =
        (TurnStartPayload) StoreTestSupport.resolvedTurnStartPayload(ownerThreadId);
    return new TurnStartPayload(
        start.reason(),
        new BranchSettings(identity.agent().agentId(), start.settings().execution()),
        start.ownerThreadId(),
        identity);
  }

  /** Accepts a new turn on an idle execution root and returns its production-frozen identity. */
  static TurnIdentity submitTurn(
      HarnessStore store,
      HarnessRuntime runtime,
      Long threadId,
      Long expectedHeadEntryId,
      String text) {
    Long actorId = nextFixtureId();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
            actorId,
            actorId.toString().substring(0, 32));
    TurnIdentity.AgentRef agent = new TurnIdentity.AgentRef(AGENT_ID, actorId, "builtin");
    TurnReceipt receipt =
        runtime.submitTurn(
            new TurnCommand.Start(
                threadId,
                actorId,
                UUID.randomUUID(),
                expectedHeadEntryId,
                null,
                AgentMessage.user(text),
                agent,
                new TurnIdentity.Placement(
                    TestIds.id(1279919446674920002L), TestIds.id(998), "/test"),
                TestIds.id(999)),
            AcceptancePreflight.IDENTITY);
    ThreadCommand accepted =
        store.transaction(
            tx -> tx.commands().find(threadId, receipt.commandSequence()).orElseThrow());
    return ((UserMessageCommandPayload) accepted.payload()).identity();
  }
}
