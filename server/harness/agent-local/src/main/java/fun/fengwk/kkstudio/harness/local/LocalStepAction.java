package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;

import java.util.List;
import java.util.UUID;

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

  record OpenStep(int step, Opening opening) implements LocalStepAction {}

  record ToolOutcome(
      UUID invocationId, ToolResultStatus status, ToolResultMessageContent content) {}

  record CloseStep(
      int step,
      List<AgentMessageContent> contents,
      List<ToolOutcome> results,
      String model,
      String effort,
      NativeStepMetadata nativeStep,
      ModelUsage usage,
      Long decodeMillis,
      boolean truncated,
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

  record WriteGapNotice() implements LocalStepAction {}

  record EnterWaiting(int jobs) implements LocalStepAction {}

  record Resume() implements LocalStepAction {}

  record Finish(LocalStepFrame.Outcome outcome) implements LocalStepAction {}
}
