package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;

import java.util.List;

/** History operations only; IDs and persistence are owned by the caller. */
public sealed interface LocalStepAction {
  sealed interface Opening {
    record InitialInput() implements Opening {}

    record Continuation() implements Opening {}

    record SteerInputs(List<String> requestIds) implements Opening {
      public SteerInputs {
        requestIds = List.copyOf(requestIds);
      }
    }

    record JobWakeup() implements Opening {}
  }

  enum StepOutcome {
    COMPLETED,
    FAILED,
    STOPPED
  }

  record OpenStep(Opening opening) implements LocalStepAction {}

  record ToolOutcome(
      String streamEpoch,
      long sequence,
      ToolResultStatus status,
      ToolResultMessageContent content) {}

  record CloseStep(
      List<AgentMessageContent> contents,
      List<ToolOutcome> results,
      String effort,
      NativeStepMetadata nativeStep,
      ModelUsage usage,
      Long decodeMillis,
      boolean continues,
      StepOutcome outcome,
      String errorCode,
      String errorMessage)
      implements LocalStepAction {
    public CloseStep {
      contents = List.copyOf(contents);
      results = List.copyOf(results);
    }
  }

  record WriteReceipt(JobReceipt receipt) implements LocalStepAction {}

  record WriteCompaction(LocalStepFrame.Compaction frame) implements LocalStepAction {}

  record EnterWaiting() implements LocalStepAction {}

  record Resume() implements LocalStepAction {}

  record Finish(LocalStepFrame.Outcome outcome, List<String> unansweredRequestIds)
      implements LocalStepAction {
    public Finish(LocalStepFrame.Outcome outcome) {
      this(outcome, List.of());
    }

    public Finish {
      unansweredRequestIds = List.copyOf(unansweredRequestIds);
    }
  }
}
