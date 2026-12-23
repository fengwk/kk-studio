package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinCompletionRenderer;
import fun.fengwk.kkstudio.harness.api.session.*;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** Writes projected facts in the caller's transaction; never schedules work. */
public final class LocalHistoryWriter {
  public record Result(ThreadState thread, UUID lastTurnEndId, String terminalStatus) {}

  public Result write(
      HarnessStore.Transaction tx,
      LocalTurnStore.Turn run,
      ThreadState thread,
      List<LocalStepAction> actions,
      Function<String, ThreadCommand> steerCommands,
      UUID closeRequestId,
      TurnEndReason stopReason) {
    var writer = new Batch(tx, run, thread);
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open) {
        if (writer.start == null) {
          var first = writer.first;
          writer.start =
              writer.add(
                  new TurnStartPayload(
                      open.opening() instanceof LocalStepAction.Opening.Continuation
                          ? TurnStartReason.CONTINUATION
                          : TurnStartReason.INPUT,
                      first.settings(),
                      first.ownerThreadId(),
                      first.contextWindow(),
                      first.maxOutputTokens(),
                      null,
                      first.executedSelection(),
                      first.capabilities(),
                      first.identity()));
        }
        if (open.opening() instanceof LocalStepAction.Opening.SteerInputs steer) {
          for (String requestId : steer.requestIds()) {
            var command = steerCommands.apply(requestId);
            var input = (UserMessageCommandPayload) command.payload();
            writer.add(new MessagePayload(input.message(), null, null));
            tx.commands().update(List.of(command.markApplied(writer.start)));
          }
        }
      } else if (action instanceof LocalStepAction.CloseStep close) {
        if (close.outcome() == LocalStepAction.StepOutcome.FAILED) {
          writer.add(
              new AssistantErrorPayload(
                  new AssistantError(
                      close.errorCode() == null ? "LOCAL_TURN_FAILED" : close.errorCode(),
                      close.errorMessage() == null
                          ? "Local execution failed."
                          : close.errorMessage()),
                  null));
        } else {
          UUID assistant =
              writer.add(
                  new MessagePayload(
                      new AgentMessage(AgentMessageRole.ASSISTANT, close.contents()),
                      new AssistantMessageMetadata(
                          GenerationStopReason.COMPLETE,
                          close.usage(),
                          close.decodeMillis(),
                          null,
                          null,
                          null,
                          close.effort(),
                          close.nativeStep()),
                      null));
          int index = 0;
          for (var result : close.results()) {
            writer.add(
                new MessagePayload(
                    new AgentMessage(AgentMessageRole.TOOL, List.of(result.content())),
                    null,
                    new ToolResultMetadata(
                        result.invocationId(),
                        assistant,
                        result.content().toolCallId(),
                        index++,
                        result.status(),
                        false,
                        null,
                        null,
                        result.content().toolName())));
          }
        }
        var outcome = TurnEndOutcome.valueOf(close.outcome().name());
        writer.end(
            outcome,
            close.continues(),
            outcome == TurnEndOutcome.FAILED
                ? TurnEndReason.TURN_FAILED
                : outcome == TurnEndOutcome.STOPPED ? stopReason : null,
            outcome == TurnEndOutcome.STOPPED ? closeRequestId : null);
      } else if (action instanceof LocalStepAction.WriteReceipt receipt) {
        writer.add(
            new NotificationPayload(
                writer.commit.nextId(),
                NotificationKind.JOB_RESULT,
                thread.id(),
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TextMessageContent(
                            ThreadJoinCompletionRenderer.render(receipt.receipt())))),
                receipt.receipt()));
      } else if (action instanceof LocalStepAction.WriteCompaction compact) {
        writer.compacted = true;
        var f = compact.frame();
        writer.add(
            new NativeCompactionPayload(
                f.trigger(),
                f.preTokens(),
                f.postTokens(),
                null,
                f.durationMs(),
                null,
                null,
                null));
      } else if (action instanceof LocalStepAction.Finish finish) {
        String kind = finish.outcome().kind();
        if (writer.start != null) {
          boolean compact = writer.first.reason() == TurnStartReason.COMPACTION;
          if (kind.equals("aborted") && closeRequestId != null && !compact) {
            writer.add(
                new AssistantErrorPayload(
                    new AssistantError(
                        AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                    null));
            writer.end(TurnEndOutcome.STOPPED, false, stopReason, closeRequestId);
          } else {
            if (kind.equals("completed")) {
              if (compact) {
                if (!writer.compacted) {
                  writer.add(
                      new NativeCompactionPayload(
                          "manual", null, null, null, null, null, null, null));
                }
              } else {
                writer.add(
                    new MessagePayload(
                        new AgentMessage(
                            AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(""))),
                        new AssistantMessageMetadata(
                            GenerationStopReason.COMPLETE,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            new NativeStepMetadata(
                                HarnessJson.STRICT_DECIMAL
                                    .readTree(writer.first.settings().execution().settingsJson())
                                    .path("runtime")
                                    .asString(),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                false,
                                false)),
                        null));
              }
              writer.end(TurnEndOutcome.COMPLETED, false, null, null);
            } else if (kind.equals("aborted")) {
              if (!compact) {
                writer.add(
                    new AssistantErrorPayload(
                        new AssistantError(
                            AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                        null));
              }
              writer.end(TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED, null);
            } else {
              throw new IllegalStateException(
                  "Failed executions must close their step before Finish");
            }
          }
        }
        writer.status =
            switch (kind) {
              case "completed" -> "SUCCEEDED";
              case "aborted" -> "CANCELLED";
              default -> "FAILED";
            };
        writer.local.end(run.id(), writer.lastEnd, writer.status);
      }
    }
    if (!writer.head.equals(thread.headEntryId())) {
      thread = thread.advanceHead(writer.head, tx.now());
      tx.threads().update(thread);
    }
    return new Result(thread, writer.lastEnd, writer.status);
  }

  private static final class Batch {
    final LocalTurnStore.Turn run;
    final DriverCommit commit;
    final LocalTurnStore local;
    final TurnStartPayload first;
    UUID head;
    UUID start;
    UUID lastEnd;
    String status;
    boolean compacted;

    Batch(HarnessStore.Transaction tx, LocalTurnStore.Turn run, ThreadState thread) {
      this.run = run;
      commit = DriverCommits.of(tx, LocalAgentDriver.ID, thread.id());
      local = commit.privateStorage(LocalTurnStore.class);
      first = (TurnStartPayload) tx.entries().find(run.startEntryId()).orElseThrow().payload();
      head = thread.headEntryId();
      var open = tx.entries().loadCurrent(head).openTurnStartEntry();
      start = open == null ? null : open.id();
      if (open != null && first.reason() == TurnStartReason.COMPACTION) {
        var path = tx.entries().loadPath(head).entries();
        boolean current = false;
        for (var entry : path) {
          current |= entry.id().equals(open.id());
          compacted |= current && entry.payload() instanceof NativeCompactionPayload;
        }
      }
      lastEnd = run.lastStepEntryId();
    }

    UUID add(EntryPayload payload) {
      UUID id = commit.nextId();
      commit.insertEntry(new Entry(id, run.sessionId(), head, payload, commit.now()));
      head = id;
      return id;
    }

    void end(TurnEndOutcome outcome, boolean continues, TurnEndReason reason, UUID request) {
      lastEnd = add(new TurnEndPayload(start, outcome, continues, reason, request));
      local.closeStep(run.id(), lastEnd);
      start = null;
    }
  }
}
