package fun.fengwk.kkstudio.harness.local;

import java.util.List;

/** Immutable facts emitted by the Local Agent bridge. Optional facts remain null. */
public sealed interface LocalStepFrame {
  String streamEpoch();

  long seq();

  record Capabilities(boolean answer, boolean approve, boolean steer, boolean stopJob) {}

  record Usage(long input, long output, long cacheRead, long cacheWrite, Long reasoning) {}

  record Context(long tokens, Long window) {}

  record Cost(String amount, String currency) {}

  record Action(
      String kind, String target, List<String> paths, String command, String description) {
    public Action {
      paths = paths == null ? null : List.copyOf(paths);
    }
  }

  record Output(String text, int images, boolean truncated, long bytes) {}

  record FileChange(String path, String status) {}

  record Session(
      String streamEpoch,
      long seq,
      String nativeSessionId,
      Capabilities capabilities,
      String model,
      String effort)
      implements LocalStepFrame {}

  record Text(String streamEpoch, long seq, int step, String text) implements LocalStepFrame {}

  record Thinking(String streamEpoch, long seq, int step, String text) implements LocalStepFrame {}

  record Tool(
      String streamEpoch,
      long seq,
      int step,
      String callId,
      String state,
      String tool,
      Action action,
      String input,
      Boolean inputTruncated,
      String result,
      Output output,
      Integer exitCode,
      List<FileChange> fileChanges)
      implements LocalStepFrame {
    public Tool {
      fileChanges = fileChanges == null ? null : List.copyOf(fileChanges);
    }
  }

  record Step(
      String streamEpoch,
      long seq,
      int step,
      boolean continues,
      String model,
      String effort,
      Usage usage,
      Context context,
      Cost cost,
      Long decodeMillis,
      Boolean truncated)
      implements LocalStepFrame {}

  record JobData(
      String jobId,
      String kind,
      String status,
      String title,
      String callId,
      String model,
      String activity,
      Integer turns,
      Integer toolCalls,
      String report,
      String error,
      String startedAt,
      boolean stoppable) {}

  record Job(String streamEpoch, long seq, JobData job) implements LocalStepFrame {}

  record Input(String streamEpoch, long seq, String requestId) implements LocalStepFrame {}

  record Waiting(String streamEpoch, long seq, int jobs) implements LocalStepFrame {}

  record Resumed(String streamEpoch, long seq) implements LocalStepFrame {}

  record Compaction(
      String streamEpoch,
      long seq,
      String trigger,
      Long preTokens,
      Long postTokens,
      Long durationMs)
      implements LocalStepFrame {}

  /** questionJson is a validated immutable JSON object, owned by the native question protocol. */
  record Question(String streamEpoch, long seq, String requestId, String questionJson)
      implements LocalStepFrame {}

  /**
   * One native permission request, from the root session or a subagent; requestId is never reused.
   */
  record Approval(
      String streamEpoch,
      long seq,
      String requestId,
      String callId,
      String tool,
      Action action,
      String input,
      Boolean inputTruncated,
      String reason,
      boolean subagent)
      implements LocalStepFrame {}

  /** The request was decided or withdrawn by the native program. */
  record ApprovalClosed(String streamEpoch, long seq, String requestId, String outcome)
      implements LocalStepFrame {}

  record Outcome(String kind, String code, String message) {}

  record Ended(String streamEpoch, long seq, Outcome outcome) implements LocalStepFrame {}
}
