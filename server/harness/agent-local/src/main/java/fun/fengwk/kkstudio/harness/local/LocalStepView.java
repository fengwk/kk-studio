package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;

import java.util.ArrayList;
import java.util.List;

/** Immutable snapshot projection; no history writes or native scheduling. */
public record LocalStepView(
    List<Content> contents, List<JobView> jobs, boolean waiting, LocalStepFrame.Question question) {
  public LocalStepView {
    contents = List.copyOf(contents);
    jobs = List.copyOf(jobs);
  }

  public sealed interface Content permits Text, Thinking, Tool {}

  public record Text(String text) implements Content {}

  public record Thinking(String text) implements Content {}

  public record Tool(
      String callId,
      String toolName,
      String rendererKey,
      String argumentsJson,
      String historyAction,
      ToolResultStatus status,
      String resultText,
      String detailsJson)
      implements Content {}

  public static List<JobView> jobs(LocalStepCheckpoint checkpoint, JsonNode journal) {
    return from(checkpoint).jobs().stream()
        .map(
            job -> {
              if (!journal.path("jobStops").has(job.jobId())) {
                return job;
              }
              return new JobView(
                  job.jobId(),
                  job.kind(),
                  JobStatus.STOPPING,
                  job.title(),
                  job.toolCallId(),
                  job.model(),
                  job.modelIdentity(),
                  job.activity(),
                  job.waitingJobs(),
                  job.turns(),
                  job.toolCalls(),
                  job.childThreadId(),
                  job.startedAt(),
                  job.deadlineAt(),
                  job.endedAt(),
                  false);
            })
        .toList();
  }

  public static LocalStepView from(LocalStepCheckpoint checkpoint) {
    var contents = new ArrayList<Content>();
    if (checkpoint.openStep() != null) {
      for (var content : LocalStepProjector.contents(checkpoint.openStep())) {
        if (content instanceof TextMessageContent text) {
          contents.add(new Text(text.text()));
        } else if (content instanceof ThinkingMessageContent thinking) {
          contents.add(new Thinking(thinking.text()));
        } else if (content instanceof ToolCallMessageContent call) {
          contents.add(
              LocalStepProjector.toolView(
                  checkpoint.openStep().tools().get(call.toolCallId()), null));
        }
      }
    }
    return new LocalStepView(
        contents, checkpoint.liveJobs(), checkpoint.waiting(), checkpoint.question());
  }
}
