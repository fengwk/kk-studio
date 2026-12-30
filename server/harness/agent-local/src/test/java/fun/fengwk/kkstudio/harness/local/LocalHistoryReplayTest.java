package fun.fengwk.kkstudio.harness.local;

import static fun.fengwk.kkstudio.harness.local.LocalStepGapViewTest.*;
import static fun.fengwk.kkstudio.harness.local.LocalStepProjectorTest.session;
import static fun.fengwk.kkstudio.harness.local.TestIds.key;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.session.*;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

class LocalHistoryReplayTest {
  @Test
  void firstStepConsumesAcknowledgedSteerWithLaunchInputAcrossBatches() {
    var history = new History(false, "one", "two");
    history.batch(session(), new LocalStepFrame.Input("e", 2, "steer:1"));
    history.batch(new LocalStepFrame.Input("e", 3, "steer:2"), text(4, 1));
    history.batch(step(5, 1, false), end(6, "completed"));

    var path = history.path();
    assertEquals(List.of(user("launch"), user("one"), user("two")), userMessages(path));
    var end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    assertEquals(end.turnStartEntryId(), history.command(1).appliedEntryId());
    assertEquals(end.turnStartEntryId(), history.command(2).appliedEntryId());
    assertEquals("SUCCEEDED", history.terminal().status());
  }

  @Test
  void acknowledgedSteerWithoutReplySurvivesSkippedStepAndAbort() {
    var history = new History(false, "still accepted");
    history.batch(session(), text(2, 1), step(3, 1, true));
    history.batch(new LocalStepFrame.Input("e", 4, "steer:1"));
    history.batch(step(6, 2, false)); // Missing the contents of step 2.
    history.batch(end(7, "aborted"));

    var path = history.path();
    assertEquals(List.of(user("launch"), user("still accepted")), userMessages(path));
    var end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.CANCELLED, end.outcome());
    assertEquals(end.turnStartEntryId(), history.command(1).appliedEntryId());
    assertFalse(EntryCurrentState.from(path).continuationDue(history.thread));
  }

  @Test
  void firstRetainedStepAfterGapStillMaterializesLaunchInput() {
    var history = new History(false);
    history.batch(session(), text(3, 1), step(4, 1, false));
    history.batch(text(5, 2), step(6, 2, false), end(7, "completed"));

    assertEquals(List.of(user("launch")), userMessages(history.path()));
    assertEquals("SUCCEEDED", history.terminal().status());
  }

  @Test
  void abortAfterSkippingStepStillClearsPersistedContinuation() {
    var history = new History(false);
    history.batch(session(), text(2, 1), step(3, 1, true));
    assertTrue(EntryCurrentState.from(history.path()).continuationDue(history.thread));
    history.batch(step(5, 2, false), end(6, "aborted"));

    var path = history.path();
    assertFalse(EntryCurrentState.from(path).continuationDue(history.thread));
    var end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.CANCELLED, end.outcome());
    assertEquals("CANCELLED", history.terminal().status());
  }

  @Test
  void completionWithoutPromisedStepFailsRatherThanSchedulingContinuation() {
    var history = new History(false);
    history.batch(session(), text(2, 1), step(3, 1, true));
    history.batch(end(4, "completed"));

    var path = history.path();
    assertFalse(EntryCurrentState.from(path).continuationDue(history.thread));
    var end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.FAILED, end.outcome());
    var error =
        assertInstanceOf(AssistantErrorPayload.class, path.entries().reversed().get(1).payload());
    assertEquals("LOCAL_STEP_INCOMPLETE", error.error().code());
    assertEquals("FAILED", history.terminal().status());
  }

  @Test
  void gapDirectlyBeforeAbortKeepsPartialToolStepAndDoesNotContinue() {
    var history = new History(false);
    history.batch(session(), tool(2, "started", null));
    history.batch(end(4, "aborted"));

    var path = history.path();
    assertFalse(EntryCurrentState.from(path).continuationDue(history.thread));
    var end = assertInstanceOf(TurnEndPayload.class, path.head().payload());
    assertEquals(TurnEndOutcome.CANCELLED, end.outcome());
    var messages =
        path.entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .toList();
    assertTrue(messages.get(1).assistantMetadata().nativeStep().truncated());
    assertEquals(ToolResultStatus.CANCELLED, messages.get(2).toolResultMetadata().status());
  }

  @ParameterizedTest
  @ValueSource(strings = {"completed", "failed", "aborted"})
  void compactionClosesOnlyAtEndPreservingResultAndReceiptsAcrossBatches(String kind) {
    var prefix = new LocalStepFrame[] {session(), text(2, 1), step(3, 1, true)};
    var compact = new LocalStepFrame.Compaction("e", 4, "native", 100L, 50L, 10L);
    var job =
        new LocalStepFrame.Job(
            "e",
            5,
            new LocalStepFrame.JobData(
                "job",
                "SHELL",
                "COMPLETED",
                "Job",
                null,
                null,
                null,
                null,
                null,
                "done",
                null,
                null,
                false));
    var finalStep = step(6, 2, false);
    var terminal = end(7, kind);
    var split = new History(true);
    split.batch(prefix);
    assertTrue(split.path().openCompactionStart().isPresent());
    split.batch(compact, job);
    assertInstanceOf(NativeCompactionPayload.class, split.path().head().payload());
    split.batch(finalStep, terminal);
    split.batch(terminal); // A replayed terminal frame must not write the receipt twice.

    var joined = new History(true);
    joined.batch(session(), text(2, 1), step(3, 1, true), compact, job, finalStep, terminal);
    var path = split.path();
    assertEquals(joined.path(), path);
    var entries = path.entries();
    assertEquals(
        List.of(
            EntryType.ROOT,
            EntryType.COMPACTION_START,
            EntryType.NATIVE_COMPACTION,
            EntryType.COMPACTION_END,
            EntryType.NOTIFICATION),
        entries.stream().map(e -> e.payload().type()).toList());
    var result = assertInstanceOf(NativeCompactionPayload.class, entries.get(2).payload());
    assertEquals("native", result.trigger());
    assertEquals(50L, result.postTokens());
    var end = assertInstanceOf(CompactionEndPayload.class, entries.get(3).payload());
    assertEquals(
        switch (kind) {
          case "completed" -> TurnEndOutcome.COMPLETED;
          case "failed" -> TurnEndOutcome.FAILED;
          default -> TurnEndOutcome.CANCELLED;
        },
        end.outcome());
    var notice = assertInstanceOf(NotificationPayload.class, path.head().payload());
    assertEquals("job", notice.job().jobId());
    assertEquals(entries.get(3).id(), split.terminal().entry());
    assertEquals(
        switch (kind) {
          case "completed" -> "SUCCEEDED";
          case "failed" -> "FAILED";
          default -> "CANCELLED";
        },
        split.terminal().status());
  }

  @Test
  void compactionDoesNotHideAcknowledgedInputWhenSuppressingModelSteps() {
    var history = new History(true, "accepted during compaction");
    history.batch(session(), new LocalStepFrame.Input("e", 2, "steer:1"), text(3, 1));
    history.batch(
        step(4, 1, false), new LocalStepFrame.Compaction("e", 5, "manual", null, null, null));
    history.batch(end(6, "completed"));

    var path = history.path();
    var compactionEnd =
        assertInstanceOf(
            CompactionEndPayload.class, path.entries().get(path.entries().size() - 2).payload());
    assertEquals(TurnEndOutcome.COMPLETED, compactionEnd.outcome());
    var terminal = assertInstanceOf(NativeTerminalPayload.class, path.head().payload());
    assertEquals(List.of(user("accepted during compaction")), terminal.unansweredInput());
    assertEquals("LOCAL_INPUT_UNANSWERED", terminal.error().code());
    assertEquals(path.head().id(), history.command(1).appliedEntryId());
    assertEquals(new Terminal(path.head().id(), "FAILED"), history.terminal());
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private static List<AgentMessage> userMessages(EntryPath path) {
    return path.entries().stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(MessagePayload.class::cast)
        .map(MessagePayload::message)
        .filter(message -> message.role() == AgentMessageRole.USER)
        .toList();
  }

  private record Terminal(Long entry, String status) {}

  /** Real public history and command stores; only Local's private row is simulated. */
  private static final class History extends InMemoryHarnessStore {
    private static final String HASH = "0".repeat(64);
    private final Long session = nextId();
    private final Long thread = nextId();
    private final Long launch = nextId();
    private final Long run = nextId();

    History(boolean compact, String... steers) {
      setNow(Instant.EPOCH);
      transaction(
          tx -> {
            Long root = tx.nextId();
            var settings = new BranchSettings(tx.nextId(), new ExecutionSelection("local", "{}"));
            var identity =
                new TurnIdentity(
                    tx.nextId(),
                    tx.nextId(),
                    tx.nextId(),
                    new TurnIdentity.AgentRef(settings.agentId(), 1L, LocalAgentDriver.ID),
                    null,
                    List.of(),
                    0);
            tx.sessions().insert(new Session(session, "session", tx.now()));
            tx.entries()
                .insert(new Entry(root, session, null, new RootPayload(settings), tx.now()));
            tx.entries()
                .insert(
                    new Entry(
                        launch,
                        session,
                        root,
                        compact
                            ? CompactionStartPayload.execution(
                                CompactionStart.nativeRequest(), settings, thread, identity)
                            : NativeLaunchPayload.execution(
                                identity, settings, thread, List.of(user("launch"))),
                        tx.now()));
            tx.threads()
                .insert(
                    new ThreadState(
                        thread,
                        session,
                        null,
                        launch,
                        HASH,
                        "main",
                        thread,
                        null,
                        ThreadKind.USER,
                        null,
                        ThreadExecutionControl.RUNNABLE,
                        0,
                        steers.length + 1,
                        0,
                        tx.now(),
                        tx.now()));
            tx.threads().lock(thread).orElseThrow();
            for (int i = 0; i < steers.length; i++) {
              tx.commands()
                  .insert(
                      List.of(
                          new ThreadCommand(
                              thread,
                              i + 1,
                              new UserMessageCommandPayload(user(steers[i]), identity, null, null),
                              key(i + 1),
                              HASH,
                              null,
                              null,
                              null,
                              tx.now(),
                              identity.actorId())));
            }
            return null;
          });
    }

    @Override
    protected InMemoryHarnessTransaction createTransaction(InMemoryState state) {
      return new InMemoryHarnessTransaction(this, state) {
        @Override
        public <T> T driverStorage(String driverId, Class<T> storageType) {
          assertEquals(LocalAgentDriver.ID, driverId);
          assertEquals(LocalExecutionStore.class, storageType);
          var local = mock(LocalExecutionStore.class);
          doAnswer(
                  call -> {
                    putDriverAttribute("lastEnd", call.getArgument(1, Long.class));
                    return null;
                  })
              .when(local)
              .closeStep(eq(run), anyLong());
          doAnswer(
                  call -> {
                    assertTrue(driverAttribute("terminal").isEmpty());
                    putDriverAttribute(
                        "terminal", new Terminal(call.getArgument(1), call.getArgument(2)));
                    return null;
                  })
              .when(local)
              .end(eq(run), anyLong(), anyString());
          return storageType.cast(local);
        }
      };
    }

    void batch(LocalStepFrame... frames) {
      transaction(
          transaction -> {
            var tx = (InMemoryHarnessTransaction) transaction;
            var current = tx.threads().lock(thread).orElseThrow();
            var queued = tx.commands().loadQueued(thread);
            var journal =
                (ObjectNode)
                    HarnessJson.STRICT_DECIMAL.readTree(
                        (String) tx.driverAttribute("journal").orElse("{}"));
            var terminal = (Terminal) tx.driverAttribute("terminal").orElse(null);
            var checkpoint = LocalStepCheckpoint.fromJournal(journal, terminal != null, "s");
            var actions = new ArrayList<LocalStepAction>();
            for (var frame : frames) {
              if (frame instanceof LocalStepFrame.Input input) {
                journal.withObjectProperty("steerReceipts").put(input.requestId(), "DELIVERED");
              }
              if (frame instanceof LocalStepFrame.Ended) {
                var pending = LocalStepProjector.pendingInputs(journal, queued);
                for (var action : actions) {
                  if (action instanceof LocalStepAction.OpenStep open
                      && open.opening() instanceof LocalStepAction.Opening.SteerInputs steer) {
                    pending.keySet().removeAll(steer.requestIds());
                  }
                }
                checkpoint = P.includePendingInputs(checkpoint, pending);
              }
              var projection = P.apply(checkpoint, frame);
              checkpoint = projection.checkpoint();
              actions.addAll(projection.actions());
            }
            if (!actions.isEmpty()) {
              var execution =
                  new LocalExecutionStore.Execution(
                      run,
                      session,
                      thread,
                      launch,
                      1L,
                      null,
                      journal.toString(),
                      null,
                      null,
                      true,
                      "e",
                      checkpoint.lastSeq(),
                      "s",
                      null,
                      (Long) tx.driverAttribute("lastEnd").orElse(null),
                      null);
              new LocalHistoryWriter()
                  .write(
                      tx,
                      execution,
                      current,
                      actions,
                      request ->
                          queued.stream()
                              .filter(command -> request.equals("steer:" + command.sequence()))
                              .findFirst()
                              .orElseThrow(),
                      null,
                      null,
                      "pi",
                      journal);
            }
            checkpoint.writeTo(journal);
            tx.putDriverAttribute("journal", journal.toString());
            return null;
          });
    }

    EntryPath path() {
      return readSnapshot(
          tx -> tx.entries().loadPath(tx.threads().find(thread).orElseThrow().headEntryId()));
    }

    ThreadCommand command(long sequence) {
      return readSnapshot(tx -> tx.commands().find(thread, sequence).orElseThrow());
    }

    Terminal terminal() {
      return readSnapshot(
          tx ->
              (Terminal)
                  ((InMemoryHarnessTransaction) tx).driverAttribute("terminal").orElseThrow());
    }
  }
}
