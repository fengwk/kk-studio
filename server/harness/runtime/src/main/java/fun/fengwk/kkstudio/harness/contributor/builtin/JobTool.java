package fun.fengwk.kkstudio.harness.contributor.builtin;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolOutcome;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 当前线程自己的后台任务操作；不读取其他线程的任务。 */
public final class JobTool implements Tool {
  private final boolean cancel;
  private final Supplier<? extends JobOperations> runtime;

  public JobTool(boolean cancel, Supplier<? extends JobOperations> runtime) {
    this.cancel = cancel;
    this.runtime = runtime;
  }

  @Override
  public ToolDescriptor descriptor() {
    String name = cancel ? "job_cancel" : "job_list";
    InputSchema schema =
        new SchemaJsonCodec()
            .decode(
                cancel
                    ? "{\"type\":\"object\",\"properties\":{\"ids\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"maxItems\":20}},\"required\":[\"ids\"],\"additionalProperties\":false}"
                    : "{\"type\":\"object\",\"properties\":{},\"required\":[],\"additionalProperties\":false}");
    return new ToolDescriptor(
        name,
        PromptRenderer.render(
            "fun/fengwk/kkstudio/harness/prompts/tools/" + name + ".md", Map.of()),
        name,
        schema,
        ToolSideEffect.READ_ONLY,
        Duration.ZERO);
  }

  @Override
  public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress) {
    var context = request.context();
    if (context == null) {
      throw new IllegalArgumentException("background task tools require durable context");
    }
    var input = HarnessJson.STRICT.readTree(request.call().argumentsJson());
    String text;
    if (!cancel) {
      if (!input.isObject() || input.size() != 0) {
        throw new IllegalArgumentException("job_list takes no arguments");
      }
      var jobs = runtime.get().listOwnJobs(context.threadId());
      text =
          jobs.isEmpty()
              ? "No background tasks are running."
              : jobs.stream()
                  .map(
                      job ->
                          job.jobId()
                              + " | "
                              + job.kind()
                              + " | "
                              + job.title()
                              + " | "
                              + job.status()
                              + " | elapsed="
                              + Math.max(
                                  0,
                                  Duration.between(job.startedAt(), context.executedAt())
                                      .toSeconds())
                              + "s"
                              + (job.agent() == null ? "" : " | " + job.agent())
                              + (job.activity() == null
                                  ? ""
                                  : " | " + job.activity().lines().findFirst().orElse(""))
                              + (job.waitingJobs() == null ? "" : " | waiting=" + job.waitingJobs())
                              + (job.deadlineAt() == null ? "" : " | deadline=" + job.deadlineAt()))
                  .collect(Collectors.joining("\n"));
    } else {
      var ids = input.path("ids");
      if (!input.isObject()
          || input.size() != 1
          || !ids.isArray()
          || ids.size() < 1
          || ids.size() > 20) {
        throw new IllegalArgumentException("ids must contain 1 to 20 Job IDs");
      }
      text =
          ids.valueStream()
              .map(
                  id -> {
                    if (!id.isString()) {
                      return "Invalid Job ID: expected a string.";
                    }
                    try {
                      String result = runtime.get().cancelOwnJob(context.threadId(), id.asString());
                      return id.asString()
                          + ": "
                          + result
                          + (result.equals("Cancellation requested.")
                              ? " The task is recorded as cancelled once it has stopped; no separate result will resume your work."
                              : "");
                    } catch (IllegalArgumentException invalid) {
                      return id.asString() + ": Invalid Job ID.";
                    } catch (RuntimeException failed) {
                      return id.asString() + ": Cancellation failed: " + failed.getMessage();
                    }
                  })
              .collect(Collectors.joining("\n"));
    }
    return new ToolOutcome(
        new ToolResult(request.call().id(), List.of(new TextResultContent(text)), false, "{}"));
  }
}
