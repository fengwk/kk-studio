package fun.fengwk.kkstudio.harness.runtime.processor;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 已获准的 {@code shell(background=true)} 调用到持久任务及其即时结果的转换。 */
final class BackgroundShell {

  static final String LIMIT_REACHED =
      "Background command not started: at most "
          + ShellJobLimits.PER_THREAD
          + " background commands may run per conversation and "
          + ShellJobLimits.PER_ENVIRONMENT
          + " per Environment. Wait for one to finish or cancel one, then try again.";

  private BackgroundShell() {}

  static boolean matches(ToolInvocationRequest request) {
    return BuiltinTools.SHELL.equals(request.call().toolName())
        && arguments(request).path("background").asBoolean(false);
  }

  static ShellJob job(ToolInvocation tool, ToolInvocationRequest request, Instant now) {
    JsonNode arguments = arguments(request);
    return new ShellJob(
        tool.id(),
        tool.threadId(),
        tool.turnStartEntryId(),
        request.binding().environmentId(),
        request.call().id(),
        arguments.required("title").asString(),
        ToolArgumentCanonicalizer.processArguments(request.call().argumentsJson()),
        ShellJobStatus.READY,
        null,
        null,
        null,
        now,
        now,
        null,
        null,
        now.plus(Duration.ofSeconds(arguments.required("timeout_seconds").asLong())));
  }

  static ToolResult started(ShellJob job) {
    var details =
        HarnessJson.STRICT
            .createObjectNode()
            .put("kind", "job.started")
            .put("jobId", job.id().toString())
            .put("jobKind", JobKind.SHELL.name())
            .put("title", job.title())
            .put("deadlineAt", job.deadlineAt().toEpochMilli());
    return new ToolResult(
        job.toolCallId(),
        List.of(
            new TextResultContent(
                "Background command started. Job ID: "
                    + job.id()
                    + ". The result will be delivered automatically; do not poll.")),
        false,
        details.toString());
  }

  private static JsonNode arguments(ToolInvocationRequest request) {
    return JsonValues.readTree(request.call().argumentsJson());
  }
}
