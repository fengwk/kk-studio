package fun.fengwk.kkstudio.harness.tool.builtin.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class TaskToolTest {

  private static final UUID INVOCATION_ID = id(1);
  private static final UUID PARENT_THREAD_ID = id(2);
  private static final UUID CHILD_THREAD_ID = id(4);
  private static final UUID PARENT_SESSION_ID = id(5);
  private static final UUID ROOT_THREAD_ID = id(6);

  @Test
  void descriptorKeepsCanonicalTaskArgumentSchema() {
    TaskTool tool = taskTool(request -> acceptance());
    ToolDescriptor descriptor = tool.descriptor();
    InputSchema schema = descriptor.inputSchema();

    assertEquals(BuiltinTools.TASK, descriptor.name());
    assertEquals("task", descriptor.rendererKey());
    assertEquals(ToolSideEffect.NON_IDEMPOTENT, descriptor.sideEffect());
    assertEquals(Duration.ZERO, descriptor.defaultTimeout());
    assertEquals(Set.of("prompt"), schema.required());
    assertEquals(
        Set.of("subagent_type", "prompt", "max_turns", "thread_id", "title"),
        schema.properties().keySet());
    assertInstanceOf(StringSchema.class, schema.properties().get("subagent_type"));
    assertInstanceOf(StringSchema.class, schema.properties().get("prompt"));
    assertInstanceOf(IntegerSchema.class, schema.properties().get("max_turns"));
    assertInstanceOf(StringSchema.class, schema.properties().get("thread_id"));
  }

  @Test
  void rejectsMalformedAndInvalidTaskArgumentsBeforeStartingRunner() {
    assertThrows(
        IllegalArgumentException.class, () -> createRequest(taskTool(request -> null), "not json"));
    assertThrows(
        IllegalArgumentException.class,
        () -> createRequest(taskTool(request -> null), "[\"coder\"]"));
    TaskTool tool =
        taskTool(
            request -> {
              throw new AssertionError("invalid arguments must not start a subagent");
            });

    assertRejected(
        tool,
        "{\"title\":\"Review task\",\"subagent_type\":\" \",\"prompt\":\"work\"}",
        "subagent_type is required");
    assertRejected(
        tool,
        "{\"title\":\"Review task\",\"subagent_type\":\" coder \",\"prompt\":\"work\"}",
        "subagent_type must not contain surrounding whitespace");
    assertRejected(
        tool,
        "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\",\"max_turns\":0}",
        "max_turns must be a positive integer");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            createRequest(
                tool,
                "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\",\"max_turns\":1.5}"));
    assertRejected(
        tool,
        "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\",\"thread_id\":\"invalid\"}",
        "thread_id must be a canonical UUID string");
  }

  @Test
  void requiresDurableToolExecutionContext() {
    TaskTool tool = taskTool(request -> acceptance());
    ToolExecutionRequest request =
        new ToolExecutionRequest(
            tool.descriptor(),
            new ToolCall(
                "call-task",
                BuiltinTools.TASK,
                "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\"}"),
            Duration.ZERO);

    assertThrows(IllegalArgumentException.class, () -> tool.execute(request, ignored -> {}));
  }

  @Test
  void validationRejectionExplainsThatTaskWasNotExecuted() {
    TaskTool tool =
        taskTool(
            request -> {
              throw new AssertionError("rejected task must not be executed");
            });

    ToolResult result =
        tool.execute(
                createRequest(
                    tool,
                    "{\"title\":\"Review task\",\"subagent_type\":\" coder \",\"prompt\":\"work\"}"),
                ignored -> {})
            .result();

    assertTrue(result.error());
    assertTrue(text(result).contains("The tool was not executed."));
    assertTrue(text(result).contains("thread_id"));
  }

  @Test
  void acceptedTaskReturnsJobImmediatelyWithoutProgressOrChildWait() {
    AtomicReference<ToolResult> running = new AtomicReference<>();
    TaskTool tool =
        taskTool(
            request -> {
              return acceptance();
            });

    ToolOutcome outcome =
        tool.execute(
            createRequest(
                tool,
                "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\"}"),
            running::set);

    assertEquals(null, running.get());
    assertFalse(outcome.result().error());
    var details = JsonMapper.builder().build().readTree(outcome.result().detailsJson());
    assertEquals("job.started", details.get("kind").stringValue());
    assertEquals(INVOCATION_ID.toString(), details.get("jobId").stringValue());
    assertEquals("SUBAGENT", details.get("jobKind").stringValue());
    assertEquals("Review task", details.get("title").stringValue());
    assertEquals(CHILD_THREAD_ID.toString(), details.get("threadId").stringValue());
    assertTrue(text(outcome.result()).contains("Do not poll"));
  }

  @Test
  void appendedInputKeepsOriginalTaskIdentifiers() {
    var accepted = acceptance();
    TaskTool tool =
        taskTool(
            request ->
                new SubagentTaskReceipt(
                    accepted.threadId(), accepted.jobId(), accepted.title(), true));
    ToolOutcome outcome =
        tool.execute(
            createRequest(
                tool, "{\"thread_id\":\"" + CHILD_THREAD_ID + "\",\"prompt\":\"more input\"}"),
            ignored -> {});
    assertFalse(outcome.result().error());
    String message = text(outcome.result());
    assertTrue(message.contains("The original task will deliver the result."));
    assertTrue(message.contains("Job ID: " + accepted.jobId()));
    assertTrue(message.contains("thread_id: " + CHILD_THREAD_ID));
    assertFalse(message.contains("original Job"));
  }

  /** 额度满由 SubagentQuotaExceededException 类型直接判定，不依赖异常文本。 */
  @Test
  void concurrencyLimitReturnsExplicitNotStartedError() {
    TaskTool tool =
        taskTool(
            request -> {
              throw new SubagentQuotaExceededException("any wording");
            });

    ToolResult result = execute(tool);

    assertTrue(result.error());
    assertEquals(
        "Task not started: the subagent concurrency limit is reached; start it again after another task finishes.",
        text(result));
  }

  @Test
  void eachAcceptedSubagentReturnsAnOrdinarySuccess() {
    TaskTool tool = taskTool(request -> acceptance());

    ToolOutcome first =
        tool.execute(
            createRequest(
                tool, "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"a\"}"),
            ignored -> {});
    ToolOutcome second =
        tool.execute(
            createRequest(
                tool, "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"b\"}"),
            ignored -> {});

    assertFalse(first.result().error());
    assertFalse(second.result().error());
  }

  @Test
  void rejectedTaskReportsNotExecutedInsteadOfUncertain() {
    TaskTool tool =
        taskTool(
            request -> {
              throw new SubagentTaskRejectedException("parent Agent is no longer available");
            });

    ToolResult result = execute(tool);

    assertTrue(result.error());
    assertEquals(
        "parent Agent is no longer available. The tool was not executed. Start a task with title, subagent_type and prompt; send input to an existing subagent with thread_id and prompt, omitting subagent_type.",
        text(result));
  }

  @Test
  void domainExceptionReportsNotExecuted() {
    TaskTool tool =
        taskTool(
            request -> {
              throw DomainException.validation("prompt", "domain rejected input");
            });

    ToolResult result = execute(tool);

    assertTrue(result.error());
    assertEquals(
        "domain rejected input. The tool was not executed. Start a task with title, subagent_type and prompt; send input to an existing subagent with thread_id and prompt, omitting subagent_type.",
        text(result));
  }

  @Test
  void otherExceptionReportsUncertainExecutionFact() {
    TaskTool tool =
        taskTool(
            request -> {
              throw new IllegalStateException("subagent failed unexpectedly");
            });

    ToolResult result = execute(tool);

    assertTrue(result.error());
    assertEquals(
        "subagent failed unexpectedly. Whether the tool took effect cannot be confirmed. Start a task with title, subagent_type and prompt; send input to an existing subagent with thread_id and prompt, omitting subagent_type.",
        text(result));
  }

  @Test
  void invalidArgumentsAreReportedWithoutStartingSubagent() {
    TaskTool tool = taskTool(request -> acceptance());

    ToolResult result =
        tool.execute(
                createRequest(
                    tool,
                    "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\" \"}"),
                ignored -> {})
            .result();

    assertTrue(result.error());
    assertTrue(text(result).contains("prompt is required"));
  }

  /** 测试统一用生产构造器：runner + 默认 ObjectMapper；工具行为只由 runner 与 arguments 决定。 */
  private static TaskTool taskTool(SubagentRunner runner) {
    return new TaskTool(runner, JsonMapper.builder().build());
  }

  private static SubagentTaskReceipt acceptance() {
    return new SubagentTaskReceipt(CHILD_THREAD_ID, INVOCATION_ID, "Review task", false);
  }

  private static ToolResult execute(TaskTool tool) {
    return tool.execute(
            createRequest(
                tool,
                "{\"title\":\"Review task\",\"subagent_type\":\"coder\",\"prompt\":\"work\"}"),
            ignored -> {})
        .result();
  }

  private static ToolExecutionRequest createRequest(TaskTool tool, String arguments) {
    ToolExecutionContext context =
        new ToolExecutionContext(
            INVOCATION_ID,
            PARENT_THREAD_ID,
            PARENT_SESSION_ID,
            Instant.EPOCH,
            TurnMediaCapabilities.NONE,
            Optional.empty());
    return new ToolExecutionRequest(
        tool.descriptor(),
        new ToolCall("call-task", BuiltinTools.TASK, arguments),
        Duration.ZERO,
        context);
  }

  private static void assertRejected(TaskTool tool, String arguments, String expected) {
    ToolResult result = tool.execute(createRequest(tool, arguments), ignored -> {}).result();
    assertTrue(result.error());
    assertTrue(text(result).contains(expected), text(result));
  }

  private static String text(ToolResult result) {
    return ((TextResultContent) result.contents().getFirst()).text();
  }

  private static UUID id(long value) {
    return UUID.fromString("00000000-0000-0000-0000-%012d".formatted(value));
  }
}
