package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Writes projected facts in the caller's transaction; never schedules work. The caller must save
 * the updated run journal in that same transaction.
 */
public final class LocalHistoryWriter {
  private static final String COMPACTION_RECEIPTS = "compactionReceipts";
  private static final String COMPACTION_INPUTS = "compactionInputs";

  public record Result(ThreadState thread) {}

  private static Long toolResultId(
      DriverCommit commit, ObjectNode journal, LocalStepAction.ToolOutcome result) {
    // The journal belongs to one run. Frame coordinates distinguish reused native call IDs.
    var calls =
        journal
            .withObjectProperty("toolResultIds")
            .withObjectProperty(result.sequence() + ":" + result.streamEpoch());
    String callId = result.content().toolCallId();
    var existing = calls.get(callId);
    if (existing != null) {
      return DecimalLongs.parsePositive(existing.asText(), "toolResultId");
    }
    Long id = commit.nextId();
    calls.put(callId, id.toString());
    return id;
  }

  public Result write(
      HarnessStore.Transaction tx,
      LocalExecutionStore.Execution run,
      ThreadState thread,
      List<LocalStepAction> actions,
      Function<String, ThreadCommand> steerCommands,
      UUID closeRequestId,
      TurnEndReason stopReason,
      ObjectNode journal) {
    return write(
        tx, run, thread, actions, steerCommands, closeRequestId, stopReason, null, journal);
  }

  public Result write(
      HarnessStore.Transaction tx,
      LocalExecutionStore.Execution run,
      ThreadState thread,
      List<LocalStepAction> actions,
      Function<String, ThreadCommand> steerCommands,
      UUID closeRequestId,
      TurnEndReason stopReason,
      String runtime,
      ObjectNode journal) {
    var writer = new Batch(tx, run, thread, runtime);
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open) {
        if (writer.compactSpan) {
          if (open.opening() instanceof LocalStepAction.Opening.SteerInputs steer) {
            var deferred = journal.withArray(COMPACTION_INPUTS);
            steer.requestIds().forEach(deferred::add);
          }
        } else {
          if (writer.start == null) {
            List<AgentMessage> launchInput =
                writer.lastEnd == null && writer.first instanceof NativeLaunchPayload launch
                    ? launch.input()
                    : List.of();
            // A gap can skip the first native step, but the first stored turn still owns the launch
            // input.
            boolean continuation =
                launchInput.isEmpty()
                    && open.opening() instanceof LocalStepAction.Opening.Continuation;
            writer.start =
                writer.add(
                    new TurnStartPayload(
                        continuation ? TurnStartReason.CONTINUATION : TurnStartReason.INPUT,
                        writer.first.settings(),
                        writer.first.ownerThreadId(),
                        writer.first.identity()));
            for (AgentMessage message : launchInput) {
              writer.add(new MessagePayload(message, null, null));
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
        }
      } else if (action instanceof LocalStepAction.CloseStep close) {
        if (!writer.compactSpan) {
          if (close.outcome() == LocalStepAction.StepOutcome.FAILED) {
            writer.add(
                new AssistantErrorPayload(
                    new AssistantError(close.errorCode(), close.errorMessage()), null));
          } else {
            Long assistant =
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
                          toolResultId(writer.commit, journal, result),
                          assistant,
                          index++,
                          result.status(),
                          null,
                          null)));
            }
          }
          switch (close.outcome()) {
            case COMPLETED -> writer.end(TurnEndOutcome.COMPLETED, close.continues(), null);
            case FAILED -> writer.end(TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED);
            case STOPPED -> writer.endStopped(closeRequestId, stopReason);
          }
        }
      } else if (action instanceof LocalStepAction.WriteReceipt receipt) {
        if (writer.compactSpan && !writer.compactionClosed) {
          // The caller commits this journal alongside the history head and event cursor.
          journal
              .withArray(COMPACTION_RECEIPTS)
              .add(HarnessJson.STRICT_DECIMAL.valueToTree(receipt.receipt()));
        } else {
          writer.writeReceipt(receipt.receipt());
        }
      } else if (action instanceof LocalStepAction.WriteCompaction compact) {
        if (!writer.compactSpan || writer.canAppendResult()) {
          var f = compact.frame();
          writer.add(
              new NativeCompactionPayload(
                  f.trigger(), f.preTokens(), f.postTokens(), null, f.durationMs()));
        }
      } else if (action instanceof LocalStepAction.Finish finish) {
        String kind = finish.outcome().kind();
        if (writer.compactSpan) {
          if (!writer.compactionClosed) {
            if (kind.equals("completed")) {
              if (writer.canAppendResult()) {
                writer.add(new NativeCompactionPayload("manual", null, null, null, null));
              }
              writer.closeCompaction(TurnEndOutcome.COMPLETED, null);
            } else if (kind.equals("aborted")) {
              if (writer.canAppendResult() && closeRequestId != null) {
                writer.add(
                    new AssistantErrorPayload(
                        new AssistantError(
                            AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                        null));
              }
              writer.endStoppedCompaction(closeRequestId, stopReason);
            } else {
              if (writer.canAppendResult()) {
                String code = finish.outcome().code();
                writer.add(
                    new AssistantErrorPayload(
                        new AssistantError(
                            code == null || code.isBlank() ? "COMPACTION_FAILED" : code,
                            "The Local compaction failed."),
                        null));
              }
              writer.closeCompaction(TurnEndOutcome.FAILED, TurnEndReason.TURN_FAILED);
            }
          }
          for (var receipt : journal.path(COMPACTION_RECEIPTS)) {
            writer.writeReceipt(HarnessJson.STRICT_DECIMAL.treeToValue(receipt, JobReceipt.class));
          }
          journal.remove(COMPACTION_RECEIPTS);
        } else if (writer.start != null) {
          if (kind.equals("completed")) {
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
            writer.end(TurnEndOutcome.COMPLETED, false, null);
          } else if (kind.equals("aborted")) {
            writer.add(
                new AssistantErrorPayload(
                    new AssistantError(
                        AssistantError.CANCELLED_CODE, "The Local turn was aborted."),
                    null));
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
        var unansweredIds = new LinkedHashSet<String>();
        if (writer.compactSpan) {
          for (var request : journal.path(COMPACTION_INPUTS)) {
            unansweredIds.add(request.asString());
          }
          journal.remove(COMPACTION_INPUTS);
        }
        unansweredIds.addAll(finish.unansweredRequestIds());
        // Compaction does not materialize model turns, so any input it accepted needs a terminal
        // fact of its own after the span, even when the compaction itself succeeded.
        if (writer.lastEnd == null || !unansweredIds.isEmpty()) {
          NativeTerminalStatus terminalStatus =
              kind.equals("aborted")
                  ? NativeTerminalStatus.CANCELLED
                  : !unansweredIds.isEmpty()
                      ? NativeTerminalStatus.FAILED
                      : NativeTerminalStatus.valueOf(writer.status);
          List<AgentMessage> unanswered = new ArrayList<>();
          List<ThreadCommand> applied = new ArrayList<>();
          for (String requestId : unansweredIds) {
            ThreadCommand command = steerCommands.apply(requestId);
            var userInput = (UserMessageCommandPayload) command.payload();
            unanswered.add(userInput.message());
            applied.add(command);
          }
          AssistantError error = null;
          if (terminalStatus == NativeTerminalStatus.FAILED) {
            String code = finish.outcome().code();
            String message = finish.outcome().message();
            if (writer.compactSpan
                && !unansweredIds.isEmpty()
                && !"LOCAL_INPUT_UNCERTAIN".equals(code)) {
              code = "LOCAL_INPUT_UNANSWERED";
              message = "The local runtime accepted this message but ended before replying.";
            }
            error =
                new AssistantError(
                    code == null || code.isBlank() ? "LOCAL_EXECUTION_FAILED" : code,
                    message == null || message.isBlank()
                        ? "The Local native execution ended before a model turn."
                        : message);
          }
          Long terminalFactId =
              writer.add(
                  NativeTerminalPayload.execution(
                      writer.first.identity(),
                      writer.first.ownerThreadId(),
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
    final HistoryStartPayload first;
    final boolean compactSpan;
    final Long compactionAnchorId;
    Long head;
    Long start;
    Long lastEnd;
    String status;
    String runtime;
    boolean spanHasResult;
    boolean compactionClosed;

    Batch(
        HarnessStore.Transaction tx,
        LocalExecutionStore.Execution run,
        ThreadState thread,
        String runtime) {
      this.run = run;
      commit = DriverCommits.of(tx, LocalAgentDriver.ID);
      local = commit.privateStorage(LocalExecutionStore.class);
      Entry startEntry = tx.entries().find(run.launchEntryId()).orElseThrow();
      EntryPayload startPayload = startEntry.payload();
      this.first = (HistoryStartPayload) startPayload;
      this.compactSpan = startPayload instanceof CompactionStartPayload;
      this.compactionAnchorId = compactSpan ? startEntry.id() : null;
      this.runtime = runtime == null ? LocalAgentDriver.decodePlan(run.plan()).runtime() : runtime;
      head = thread.headEntryId();
      lastEnd = run.lastTurnEndEntryId();
      if (compactSpan) {
        var path = tx.entries().loadPath(head).entries();
        boolean current = false;
        for (var entry : path) {
          current |= entry.id().equals(compactionAnchorId);
          if (current) {
            if (entry.payload() instanceof CompactionEndPayload end
                && end.compactionStartEntryId().equals(compactionAnchorId)) {
              compactionClosed = true;
              lastEnd = entry.id();
              break;
            }
            spanHasResult |=
                entry.payload() instanceof NativeCompactionPayload
                    || entry.payload() instanceof AssistantErrorPayload;
          }
        }
        start = null;
      } else {
        var open = tx.entries().loadCurrent(head).openTurnStartEntry();
        start = open == null ? null : open.id();
      }
    }

    boolean canAppendResult() {
      return !compactionClosed && !spanHasResult;
    }

    void writeReceipt(JobReceipt receipt) {
      add(
          new NotificationPayload(
              UUID.nameUUIDFromBytes(
                  ("local-job-result:" + run.id() + ":" + receipt.jobId())
                      .getBytes(StandardCharsets.UTF_8)),
              NotificationKind.JOB_RESULT,
              run.threadId(),
              receipt,
              null));
    }

    void endStoppedCompaction(UUID request, TurnEndReason reason) {
      if (request == null) {
        closeCompaction(TurnEndOutcome.CANCELLED, TurnEndReason.CANCELLED);
      } else {
        closeCompaction(TurnEndOutcome.STOPPED, reason);
      }
    }

    void closeCompaction(TurnEndOutcome outcome, TurnEndReason reason) {
      if (!compactionClosed) {
        lastEnd = add(new CompactionEndPayload(compactionAnchorId, outcome, false, reason));
        compactionClosed = true;
        local.closeStep(run.id(), lastEnd);
      }
    }

    Long add(EntryPayload payload) {
      if (compactSpan
          && (payload instanceof NativeCompactionPayload
              || payload instanceof AssistantErrorPayload)) {
        spanHasResult = true;
      }
      Long id = commit.nextId();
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
