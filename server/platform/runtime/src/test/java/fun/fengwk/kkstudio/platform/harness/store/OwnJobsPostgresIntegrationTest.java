package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinDriver;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Child;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Ticket;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 模型工具入口只允许取消当前线程自己的子任务或 shell。 */
class OwnJobsPostgresIntegrationTest {
  @Test
  void ownsListsAndCancelsChildAndShellWhileParentStepIsOpen() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var drivers =
        new DriverRegistry(
            List.of(
                builtinDriver(
                    store,
                    (thread, session, path, preparationJson) ->
                        new TurnResolver.Resolved(
                            PostgresqlThreadProcessorTestSupport.consistentRequest(
                                path, succeededRequest())))));
    var runtime = new HarnessRuntime(store, drivers, () -> new CompactionConfig(20_000));
    var parent = PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, "parent");
    var foreign = PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, "other");
    Long invocation = nextFixtureId();
    SpawnTestSupport.acceptAndJoin(
        runtime,
        new Child(
            nextFixtureId(),
            nextFixtureId(),
            parent.threadId(),
            new UserMessageCommandPayload(AgentMessage.user("child"))),
        Ticket.task(
            invocation,
            parent.threadId(),
            runtime.getThreadSnapshot(parent.threadId()).thread().headEntryId(),
            CREATION_REQUEST_HASH,
            "worker",
            3,
            4,
            8),
        AcceptancePreflight.IDENTITY);
    Long environment = nextFixtureId();
    PostgresqlHarnessStoreFixture.seedEnvironment(environment);
    Long shellId = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(parent.threadId());
          tx.shellJobs()
              .insert(
                  new ShellJob(
                      shellId,
                      parent.threadId(),
                      parent.turnStartEntryId(),
                      EnvironmentId.of(environment),
                      "shell-call",
                      "Build",
                      "{\"command\":\"echo build\"}",
                      ShellJobStatus.READY,
                      null,
                      null,
                      null,
                      tx.now(),
                      tx.now(),
                      null,
                      null,
                      tx.now().plusSeconds(60)));
          return null;
        });
    assertEquals(
        Set.of(invocation.toString(), shellId.toString()),
        runtime.listOwnJobs(parent.threadId()).stream()
            .map(job -> job.jobId())
            .collect(Collectors.toSet()));
    assertEquals("Not found.", runtime.cancelOwnJob(foreign.threadId(), invocation.toString()));
    assertEquals("Not found.", runtime.cancelOwnJob(foreign.threadId(), shellId.toString()));
    assertEquals("Not found.", runtime.cancelOwnJob(parent.threadId(), nextFixtureId().toString()));
    assertThrows(
        IllegalArgumentException.class, () -> runtime.cancelOwnJob(parent.threadId(), "invalid"));
    assertEquals(
        "Cancellation requested.", runtime.cancelOwnJob(parent.threadId(), invocation.toString()));
    assertEquals(
        "Cancellation requested.", runtime.cancelOwnJob(parent.threadId(), shellId.toString()));
    Supplier<ThreadCommand> receipt =
        () ->
            store.transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(
                            parent.threadId(),
                            CommandKeyKind.JOB_RESULT,
                            CommandKeyKind.JOB_RESULT.forInvocation(shellId))
                        .orElseThrow());
    var finished = receipt.get();
    assertEquals(
        JobStatus.CANCELLED,
        ((NotificationCommandPayload) finished.payload()).notification().job().status());
    assertEquals("Already finished.", runtime.cancelOwnJob(parent.threadId(), shellId.toString()));
    assertEquals(finished, receipt.get());
    // Cancellation receipts stay queued while the parent's model/tool step is open.
    assertTrue(
        runtime.getThreadHistory(parent.threadId()).path().entries().stream()
            .noneMatch(entry -> entry.payload() instanceof NotificationPayload));
    assertTrue(
        runtime.getThreadSnapshot(parent.threadId()).entryState().openTurnStart().isPresent());
  }
}
