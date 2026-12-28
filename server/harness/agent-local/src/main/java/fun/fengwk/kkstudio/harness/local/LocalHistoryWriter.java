package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.session.*;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Writes projected facts in the caller's transaction; never schedules work. */
public final class LocalHistoryWriter {
  public record Result(ThreadState thread) {}

  public Result write(
      HarnessStore.Transaction tx,
      LocalExecutionStore.Execution run,
      ThreadState thread,
      List<LocalStepAction> actions,
      Function<String, ThreadCommand> steerCommands,
      UUID closeRequestId,
      TurnEndReason stopReason) {
    return write(tx, run, thread, actions, steerCommands, closeRequestId, stopReason, null);
  }

  public Result write(
      HarnessStore.Transaction tx,
      LocalExecutionStore.Execution run,
      ThreadState thread,
      List<LocalStepAction> actions,
      Function<String, ThreadCommand> steerCommands,
      UUID closeRequestId,
      TurnEndReason stopReason,
      String runtime) {
    var writer = new Batch(tx, run, thread, runtime);
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open) {
        if (writer.start == null) {
          TurnStartReason turnReason =
              open.opening() instanceof LocalStepAction.Opening.Continuation
                  ? TurnStartReason.CONTINUATION
                  : TurnStartReason.INPUT;
          writer.start =
              writer.add(
                  new TurnStartPayload(
                      turnReason, writer.settings, writer.ownerThreadId, null, writer.identity));
          if (writer.initialInputPending) {
            writer.initialInputPending = false;
            if (turnReason == TurnStartReason.INPUT) {
              for (AgentMessage message : writer.initialInput) {
                writer.add(new MessagePayload(message, null, null));
              }
            }
          }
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
                  new AssistantError(close.errorCode(), close.errorMessage()), null));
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
                        result.invocationId(), assistant, index++, result.status(), null, null)));
          }
        }
        switch (close.outcome()) {
          case COMPLETED -> writer.end(TurnEndOutcome.COMPLETED, close.continues(), null);
          case FAILED -> writer.end(TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED);
          case STOPPED -> writer.endStopped(closeRequestId, stopReason);
        }
      } else if (action instanceof LocalStepAction.WriteReceipt receipt) {
        writer.add(
            new NotificationPayload(
                writer.commit.nextId(),
                NotificationKind.JOB_RESULT,
                thread.id(),
                receipt.receipt(),
                null));
      } else if (action instanceof LocalStepAction.WriteCompaction compact) {
        writer.compacted = true;
        var f = compact.frame();
        writer.add(
            new NativeCompactionPayload(
                f.trigger(), f.preTokens(), f.postTokens(), null, f.durationMs()));
      } else if (action instanceof LocalStepAction.Finish finish) {
        String kind = finish.outcome().kind();
        if (writer.start != null) {
          boolean compact = writer.reason == TurnStartReason.COMPACTION;
          if (kind.equals("completed")) {
            if (compact) {
              if (!writer.compacted) {
                writer.add(new NativeCompactionPayload("manual", null, null, null, null));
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
                              writer.runtime, null, null, null, null, null, null, false, false)),
                      null));
            }
            writer.end(TurnEndOutcome.COMPLETED, false, null);
          } else if (kind.equals("aborted")) {
            if (!compact || (closeRequestId != null && !writer.compacted)) {
              writer.add(
                  new AssistantErrorPayload(
                      new AssistantError(
                          AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                      null));
            }
            writer.endStopped(closeRequestId, stopReason);
          } else {
            throw new IllegalStateException(
                "Failed executions must close their step before Finish");
          }
        }
        writer.status =
            switch (kind) {
              case "completed" -> "SUCCEEDED";
              case "aborted" -> "CANCELLED";
              default -> "FAILED";
            };
        if (writer.lastEnd == null) {
          NativeTerminalStatus terminalStatus =
              kind.equals("aborted")
                  ? NativeTerminalStatus.CANCELLED
                  : !finish.unansweredRequestIds().isEmpty()
                      ? NativeTerminalStatus.FAILED
                      : NativeTerminalStatus.valueOf(writer.status);
          List<AgentMessage> unanswered = new ArrayList<>();
          List<ThreadCommand> applied = new ArrayList<>();
          for (String requestId : finish.unansweredRequestIds()) {
            ThreadCommand command = steerCommands.apply(requestId);
            var userInput = (UserMessageCommandPayload) command.payload();
            unanswered.add(userInput.message());
            applied.add(command);
          }
          AssistantError error = null;
          if (terminalStatus == NativeTerminalStatus.FAILED) {
            String code = finish.outcome().code();
            String message = finish.outcome().message();
            error =
                new AssistantError(
                    code == null || code.isBlank() ? "LOCAL_EXECUTION_FAILED" : code,
                    message == null || message.isBlank()
                        ? "The Local native execution ended before a model turn."
                        : message);
          }
          UUID terminalFactId =
              writer.add(
                  NativeTerminalPayload.execution(
                      Objects.requireNonNull(writer.identity, "identity"),
                      writer.ownerThreadId,
                      terminalStatus,
                      error,
                      unanswered));
          if (!applied.isEmpty()) {
            tx.commands()
                .update(
                    applied.stream().map(command -> command.markApplied(terminalFactId)).toList());
          }
          writer.local.end(run.id(), terminalFactId, terminalStatus.name());
        } else {
          writer.local.end(run.id(), writer.lastEnd, writer.status);
        }
      }
    }
    if (!writer.head.equals(thread.headEntryId())) {
      thread = thread.advanceHead(writer.head, tx.now());
      tx.threads().update(thread);
    }
    return new Result(thread);
  }

  private static final class Batch {
    final LocalExecutionStore.Execution run;
    final DriverCommit commit;
    final LocalExecutionStore local;
    final BranchSettings settings;
    final UUID ownerThreadId;
    final TurnIdentity identity;
    final TurnStartReason reason;
    final List<AgentMessage> initialInput;
    boolean initialInputPending;
    UUID head;
    UUID start;
    UUID lastEnd;
    String status;
    String runtime;
    boolean compacted;

    Batch(
        HarnessStore.Transaction tx,
        LocalExecutionStore.Execution run,
        ThreadState thread,
        String runtime) {
      this.run = run;
      commit = DriverCommits.of(tx, LocalAgentDriver.ID);
      local = commit.privateStorage(LocalExecutionStore.class);
      var launchEntry = tx.entries().find(run.launchEntryId()).orElseThrow();
      if (launchEntry.payload() instanceof NativeLaunchPayload launch) {
        settings = launch.settings();
        ownerThreadId = launch.ownerThreadId();
        identity = launch.identity();
        reason = TurnStartReason.INPUT;
        initialInput = launch.input();
      } else if (launchEntry.payload() instanceof TurnStartPayload first) {
        settings = first.settings();
        ownerThreadId = first.ownerThreadId();
        identity = first.identity();
        reason = first.reason();
        initialInput = List.of();
      } else {
        throw new IllegalStateException("local launch entry is not a launch anchor");
      }
      this.runtime = runtime == null ? LocalAgentDriver.decodePlan(run.plan()).runtime() : runtime;
      head = thread.headEntryId();
      var headPath = tx.entries().loadPath(head).entries();
      boolean turnAlreadyStarted = false;
      boolean afterLaunch = false;
      for (Entry entry : headPath) {
        if (entry.id().equals(run.launchEntryId())) {
          afterLaunch = true;
        } else if (afterLaunch && entry.payload() instanceof TurnStartPayload) {
          turnAlreadyStarted = true;
          break;
        }
      }
      initialInputPending = !initialInput.isEmpty() && !turnAlreadyStarted;
      var open = tx.entries().loadCurrent(head).openTurnStartEntry();
      start = open == null ? null : open.id();
      if (open != null && reason == TurnStartReason.COMPACTION) {
        var path = tx.entries().loadPath(head).entries();
        boolean current = false;
        for (var entry : path) {
          current |= entry.id().equals(open.id());
          compacted |= current && entry.payload() instanceof NativeCompactionPayload;
        }
      }
      lastEnd = run.lastTurnEndEntryId();
    }

    UUID add(EntryPayload payload) {
      UUID id = commit.nextId();
      commit.insertEntry(new Entry(id, run.sessionId(), head, payload, commit.now()));
      head = id;
      return id;
    }

    /**
     * Without a stop request the native runtime aborted by itself, which history calls cancelled.
     */
    void endStopped(UUID request, TurnEndReason reason) {
      if (request == null) {
        end(TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED);
      } else {
        end(TurnEndOutcome.STOPPED, false, reason);
      }
    }

    void end(TurnEndOutcome outcome, boolean continues, TurnEndReason reason) {
      lastEnd = add(new TurnEndPayload(start, outcome, continues, reason));
      local.closeStep(run.id(), lastEnd);
      start = null;
    }
  }
}
