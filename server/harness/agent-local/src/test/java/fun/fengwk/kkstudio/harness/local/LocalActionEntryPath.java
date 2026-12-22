package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.entry.*;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.api.session.*;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.time.Instant;
import java.util.*;

/** C3 write contract exercised against the production path validator, not a test validator. */
final class LocalActionEntryPath {
  private final List<Entry> entries = new ArrayList<>();
  private final BranchSettings settings =
      new BranchSettings("fixture", new ExecutionSelection("local", "{}"));
  private UUID start;

  LocalActionEntryPath() {
    add(new RootPayload(settings));
  }

  private UUID add(EntryPayload payload) {
    UUID id = new UUID(0, entries.size() + 1);
    entries.add(
        new Entry(
            id,
            new UUID(1, 1),
            entries.isEmpty() ? null : entries.getLast().id(),
            payload,
            Instant.EPOCH));
    return id;
  }

  private static AgentMessage user(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  EntryPath convert(List<LocalStepAction> actions) {
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open) {
        boolean continuation = open.opening() instanceof LocalStepAction.Opening.Continuation;
        start =
            add(
                new TurnStartPayload(
                    continuation ? TurnStartReason.CONTINUATION : TurnStartReason.INPUT,
                    settings,
                    new UUID(2, 1)));
        if (!continuation) {
          add(new MessagePayload(user(open.opening().toString()), null, null));
        }
      } else if (action instanceof LocalStepAction.CloseStep close) {
        if (close.outcome() == LocalStepAction.StepOutcome.FAILED) {
          add(
              new AssistantErrorPayload(
                  new AssistantError(
                      close.errorCode() == null ? "LOCAL_TURN_FAILED" : close.errorCode(),
                      close.errorMessage() == null
                          ? "Local execution failed."
                          : close.errorMessage()),
                  null));
        } else {
          UUID assistant =
              add(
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
            add(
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
        add(
            new TurnEndPayload(
                start,
                outcome,
                close.continues(),
                outcome == TurnEndOutcome.FAILED
                    ? TurnEndReason.TURN_FAILED
                    : outcome == TurnEndOutcome.STOPPED ? TurnEndReason.USER_STOP : null,
                outcome == TurnEndOutcome.STOPPED ? new UUID(3, 1) : null));
      } else if (action instanceof LocalStepAction.WriteReceipt receipt) {
        add(
            new NotificationPayload(
                new UUID(4, entries.size()),
                NotificationKind.JOB_RESULT,
                new UUID(2, 1),
                user("Job result"),
                receipt.receipt()));
      } else if (action instanceof LocalStepAction.WriteCompaction compact) {
        var f = compact.frame();
        add(
            new NativeCompactionPayload(
                f.trigger(),
                f.preTokens(),
                f.postTokens(),
                null,
                f.durationMs(),
                null,
                null,
                null));
      } else if (action instanceof LocalStepAction.WriteGapNotice) {
        add(
            new CustomMessagePayload(
                "core", "message", "message", user("Partial process history is missing."), "{}"));
      }
    }
    return new EntryPath(entries);
  }
}
