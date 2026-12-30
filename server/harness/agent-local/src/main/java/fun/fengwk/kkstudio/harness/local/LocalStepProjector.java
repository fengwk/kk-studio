package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Pure bridge-step projection; scheduling and persistence belong to callers. */
public final class LocalStepProjector {
  private final String runtime;

  public LocalStepProjector(String runtime) {
    if (runtime == null || runtime.isBlank()) {
      throw new IllegalArgumentException("runtime must be nonblank");
    }
    this.runtime = runtime;
  }

  public record Projection(LocalStepCheckpoint checkpoint, List<LocalStepAction> actions) {
    public Projection {
      actions = List.copyOf(actions);
    }
  }

  public Projection apply(LocalStepCheckpoint checkpoint, LocalStepFrame frame) {
    if (Objects.equals(checkpoint.streamEpoch(), frame.streamEpoch())
        && frame.seq() <= checkpoint.lastSeq()) {
      return new Projection(checkpoint, List.of());
    }
    if (checkpoint.streamEpoch() != null && !checkpoint.streamEpoch().equals(frame.streamEpoch())) {
      throw protocol("Epoch changed");
    }
    if (checkpoint.ended()) {
      throw protocol("Execution already ended");
    }
    if (frame instanceof LocalStepFrame.Ended end
        && end.seq() == checkpoint.lastSeq() + 1
        && checkpoint.openStep() != null
        && checkpoint.pendingClose() == null
        && !checkpoint.realigning()
        && !end.outcome().kind().equals("completed")) {
      // The native process can die inside a step; the Daemon then reports only the failed end.
      return settle(checkpoint, end.outcome(), frame);
    }
    var state = new State(checkpoint);
    var actions = new ArrayList<LocalStepAction>();
    if (frame.seq() != checkpoint.lastSeq() + 1 && !state.realigning) {
      state.gap = true;
      state.realigning = true;
      state.allowJump = true;
      if (state.open != null) {
        if (state.pending == null) {
          state.pending =
              new LocalStepFrame.Step(
                  frame.streamEpoch(),
                  frame.seq(),
                  state.open.number(),
                  !(frame instanceof LocalStepFrame.Ended),
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  true);
        }
        boolean stopped =
            frame instanceof LocalStepFrame.Ended end && end.outcome().kind().equals("aborted");
        state.close(
            stopped ? LocalStepAction.StepOutcome.STOPPED : LocalStepAction.StepOutcome.COMPLETED,
            actions);
      }
    }
    boolean finalGap = state.realigning && frame instanceof LocalStepFrame.Ended;
    if (state.realigning) {
      if (frame instanceof LocalStepFrame.Text
          || frame instanceof LocalStepFrame.Thinking
          || frame instanceof LocalStepFrame.Tool) {
        return new Projection(state.freeze(frame), actions);
      }
      if (frame instanceof LocalStepFrame.Step step) {
        state.closed = step.step();
        // This frame realigns numbering but writes no history boundary.
        state.realigning = false;
        state.question = null;
        return new Projection(state.freeze(frame), actions);
      }
      if (!sideband(frame)
          && !(frame instanceof LocalStepFrame.Session)
          && !(frame instanceof LocalStepFrame.Question)) {
        state.realigning = false;
      }
    }

    if (state.pending != null && !sideband(frame)) {
      boolean stopped =
          frame instanceof LocalStepFrame.Ended end && end.outcome().kind().equals("aborted");
      state.close(
          stopped ? LocalStepAction.StepOutcome.STOPPED : LocalStepAction.StepOutcome.COMPLETED,
          actions);
    }
    if (frame instanceof LocalStepFrame.Session session) {
      if (state.session != null || checkpoint.lastSeq() != 0) {
        throw protocol("Unexpected session");
      }
      state.session = session;
    } else {
      boolean neverOpened =
          checkpoint.lastSeq() == 0
              && frame instanceof LocalStepFrame.Ended end
              && !end.outcome().kind().equals("completed");
      if (state.session == null && !state.gap && !neverOpened) {
        throw protocol("Missing session");
      }
      if (frame instanceof LocalStepFrame.Job job) {
        state.job(job.job(), actions);
      } else if (sideband(frame)) {
        // Pending approvals live in the journal, and subagent content in its own tables.
      } else if (frame instanceof LocalStepFrame.Text
          || frame instanceof LocalStepFrame.Thinking
          || frame instanceof LocalStepFrame.Tool
          || frame instanceof LocalStepFrame.Step) {
        int number =
            frame instanceof LocalStepFrame.Text t
                ? t.step()
                : frame instanceof LocalStepFrame.Thinking t
                    ? t.step()
                    : frame instanceof LocalStepFrame.Tool t
                        ? t.step()
                        : ((LocalStepFrame.Step) frame).step();
        state.question = null;
        if (state.open != null
            ? state.open.number() != number
            : (state.allowJump ? number <= state.closed : number != state.closed + 1)) {
          throw protocol("Non-contiguous step");
        }
        if (state.open == null) {
          actions.add(new LocalStepAction.OpenStep(state.opening()));
          boolean gapBefore = state.allowJump;
          state.allowJump = false;
          state.inputs.clear();
          state.uncertainInputs = false;
          state.receipt = false;
          state.waiting = false;
          state.open = new LocalStepCheckpoint.OpenStep(number, null, Map.of(), gapBefore);
        }
        if (frame instanceof LocalStepFrame.Text t) {
          state.open = append(state.open, "text", t.text());
        } else if (frame instanceof LocalStepFrame.Thinking t) {
          state.open = append(state.open, "thinking", t.text());
        } else if (frame instanceof LocalStepFrame.Tool t) {
          var previous = state.open.tools().get(t.callId());
          if (previous == null) {
            state.open = append(state.open, "tool", t.callId());
          }
          var tools = new LinkedHashMap<>(state.open.tools());
          tools.put(t.callId(), merge(previous, t));
          state.open =
              new LocalStepCheckpoint.OpenStep(
                  number, state.open.contents(), tools, state.open.gapBefore());
        } else {
          state.pending = (LocalStepFrame.Step) frame;
          if (state.pending.continues()) {
            state.close(LocalStepAction.StepOutcome.COMPLETED, actions);
          }
        }
      } else if (frame instanceof LocalStepFrame.Question question) {
        state.question = question;
      } else {
        if (state.open != null) {
          throw protocol("Boundary inside an unfinished step");
        }
        if (frame instanceof LocalStepFrame.Input input) {
          state.inputs.add(input.requestId());
        } else if (frame instanceof LocalStepFrame.Waiting) {
          if (state.lastContinues && !state.gap) {
            throw protocol("Waiting after continuing step");
          }
          state.waiting = true;
          actions.add(new LocalStepAction.EnterWaiting());
        } else if (frame instanceof LocalStepFrame.Resumed) {
          state.waiting = false;
          actions.add(new LocalStepAction.Resume());
        } else if (frame instanceof LocalStepFrame.Compaction compact) {
          actions.add(new LocalStepAction.WriteCompaction(compact));
        } else if (frame instanceof LocalStepFrame.Ended end) {
          finish(state, end.outcome(), finalGap, actions);
        }
      }
    }
    return new Projection(state.freeze(frame), actions);
  }

  /** Facts about background work or other sessions, which can arrive at any point of a step. */
  private static boolean sideband(LocalStepFrame frame) {
    return frame instanceof LocalStepFrame.Job
        || frame instanceof LocalStepFrame.Approval
        || frame instanceof LocalStepFrame.ApprovalClosed
        || frame instanceof LocalStepFrame.Subagent
        || frame instanceof LocalStepFrame.SubagentItem
        || frame instanceof LocalStepFrame.SubagentDropped;
  }

  public static Map<String, String> pendingInputs(JsonNode journal, List<ThreadCommand> commands) {
    var result = new LinkedHashMap<String, String>();
    String pending = journal.path("pendingSteer").asString("");
    for (var command : commands) {
      String request = "steer:" + command.sequence();
      String receipt = journal.path("steerReceipts").path(request).asString();
      if (receipt.equals("DELIVERED") || receipt.equals("DELIVERY_UNKNOWN")) {
        result.put(request, receipt);
      } else if (request.equals(pending)) {
        result.put(request, "DELIVERY_UNKNOWN");
      }
    }
    return result;
  }

  /**
   * Adds delivered commands that never received a native input acknowledgement before termination.
   */
  public LocalStepCheckpoint includePendingInputs(
      LocalStepCheckpoint checkpoint, Map<String, String> receipts) {
    if (checkpoint.ended()) {
      return checkpoint;
    }
    var state = new State(checkpoint);
    for (var receipt : receipts.entrySet()) {
      if (!state.inputs.contains(receipt.getKey())) {
        state.inputs.add(receipt.getKey());
        state.uncertainInputs |= receipt.getValue().equals("DELIVERY_UNKNOWN");
      }
    }
    return state.freeze(new LocalStepFrame.Resumed(checkpoint.streamEpoch(), checkpoint.lastSeq()));
  }

  private void finish(
      State state,
      LocalStepFrame.Outcome outcome,
      boolean finalGap,
      List<LocalStepAction> actions) {
    state.question = null;
    for (var job :
        state.jobs.values().stream()
            .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
            .toList()) {
      actions.add(
          new LocalStepAction.WriteReceipt(
              new JobReceipt(
                  job.jobId(),
                  job.kind(),
                  JobStatus.UNKNOWN,
                  job.title(),
                  job.toolCallId(),
                  null,
                  null,
                  null,
                  null,
                  JobSource.NATIVE)));
    }
    state.jobs.clear();
    var ending = outcome;
    if (ending.kind().equals("completed")) {
      if (finalGap || (state.lastContinues && state.allowJump)) {
        ending =
            new LocalStepFrame.Outcome(
                "failed", "HISTORY_GAP", "Local turn event history is incomplete.");
      } else if (state.lastContinues) {
        ending =
            new LocalStepFrame.Outcome(
                "failed", "LOCAL_STEP_INCOMPLETE", "The local runtime ended before the next step.");
      }
    }
    boolean unanswered = !state.inputs.isEmpty();
    String inputError = state.uncertainInputs ? "LOCAL_INPUT_UNCERTAIN" : "LOCAL_INPUT_UNANSWERED";
    boolean modelStepSeen = state.closed > 0 || state.open != null;
    LocalStepFrame.Outcome resultOutcome = ending;
    List<String> unansweredRequestIds = List.of();
    if (!modelStepSeen && !finalGap) {
      // 从未收到模型步骤证据：不写伪 OpenStep/TURN_START/TURN_END，交由 HistoryWriter 落独立终止事实。
      unansweredRequestIds = List.copyOf(state.inputs);
      if (unanswered || ending.kind().equals("handled") || ending.kind().equals("failed")) {
        String code =
            unanswered
                ? inputError
                : ending.kind().equals("handled")
                    ? "LOCAL_INPUT_HANDLED"
                    : historyErrorCode(ending.code());
        String message =
            unanswered
                ? state.uncertainInputs
                    ? "Whether the local runtime received this message could not be confirmed before it ended."
                    : "The local runtime accepted this message but ended before replying."
                : ending.kind().equals("handled")
                    ? "The local runtime handled this input itself without a model reply."
                    : historyErrorMessage(ending.message());
        resultOutcome = new LocalStepFrame.Outcome(ending.kind(), code, message);
      }
    } else if (unanswered
        || ending.kind().equals("failed")
        || ending.kind().equals("handled")
        || (state.lastContinues && ending.kind().equals("aborted"))) {
      boolean handled = ending.kind().equals("handled");
      int number = state.closed + 1;
      actions.add(
          new LocalStepAction.OpenStep(
              unanswered
                  ? new LocalStepAction.Opening.SteerInputs(state.inputs)
                  : state.closed == 0
                      ? new LocalStepAction.Opening.InitialInput()
                      : new LocalStepAction.Opening.Continuation()));
      String message =
          unanswered
              ? state.uncertainInputs
                  ? "Whether the local runtime received this message could not be confirmed before it ended."
                  : "The local runtime accepted this message but ended before replying."
              : handled
                  ? "The local runtime handled this input itself without a model reply."
                  : historyErrorMessage(ending.message());
      boolean stopped = ending.kind().equals("aborted");
      if (unanswered) {
        resultOutcome = new LocalStepFrame.Outcome(ending.kind(), inputError, message);
      }
      actions.add(
          new LocalStepAction.CloseStep(
              stopped ? List.of(new TextMessageContent("")) : List.of(),
              List.of(),
              null,
              new NativeStepMetadata(
                  runtime, null, null, null, null, null, null, false, state.allowJump),
              null,
              null,
              false,
              stopped ? LocalStepAction.StepOutcome.STOPPED : LocalStepAction.StepOutcome.FAILED,
              stopped
                  ? null
                  : unanswered
                      ? inputError
                      : handled ? "LOCAL_INPUT_HANDLED" : historyErrorCode(ending.code()),
              stopped ? null : message));
      state.closed = number;
    }
    state.ended = true;
    state.lastContinues = false;
    state.waiting = false;
    state.inputs.clear();
    actions.add(new LocalStepAction.Finish(resultOutcome, unansweredRequestIds));
  }

  /** Settles locally known facts when no usable native terminal frame exists. */
  public Projection terminate(LocalStepCheckpoint checkpoint, LocalStepFrame.Outcome outcome) {
    if (checkpoint.ended()) {
      return new Projection(checkpoint, List.of());
    }
    return settle(
        checkpoint,
        outcome,
        new LocalStepFrame.Resumed(checkpoint.streamEpoch(), checkpoint.lastSeq()));
  }

  private Projection settle(
      LocalStepCheckpoint checkpoint, LocalStepFrame.Outcome outcome, LocalStepFrame cursor) {
    var state = new State(checkpoint);
    var actions = new ArrayList<LocalStepAction>();
    boolean aborted = outcome.kind().equals("aborted");
    if (state.open != null) {
      if (state.pending == null) {
        state.pending =
            new LocalStepFrame.Step(
                checkpoint.streamEpoch(),
                checkpoint.lastSeq(),
                state.open.number(),
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                !aborted);
      }
      state.close(
          aborted ? LocalStepAction.StepOutcome.STOPPED : LocalStepAction.StepOutcome.COMPLETED,
          actions);
    }
    for (var job :
        state.jobs.values().stream()
            .sorted(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId))
            .toList()) {
      actions.add(
          new LocalStepAction.WriteReceipt(
              new JobReceipt(
                  job.jobId(),
                  job.kind(),
                  aborted ? JobStatus.CANCELLED : JobStatus.UNKNOWN,
                  job.title(),
                  job.toolCallId(),
                  null,
                  null,
                  null,
                  null,
                  JobSource.NATIVE)));
    }
    state.jobs.clear();
    state.realigning = false;
    finish(state, outcome, false, actions);
    return new Projection(state.freeze(cursor), actions);
  }

  private final class State {
    LocalStepFrame.Session session;
    LocalStepCheckpoint.OpenStep open;
    LocalStepFrame.Step pending;
    LocalStepFrame.Question question;
    int closed;
    boolean receipt, waiting, ended, lastContinues, realigning, allowJump;
    final ArrayList<String> inputs;
    final LinkedHashMap<String, JobView> jobs = new LinkedHashMap<>();
    final ArrayList<JobReceipt> receipts;
    boolean gap;
    boolean uncertainInputs;

    State(LocalStepCheckpoint c) {
      uncertainInputs = c.uncertainInputs();
      session = c.nativeSession();
      open = c.openStep();
      pending = c.pendingClose();
      question = c.question();
      closed = c.lastClosedStep();
      receipt = c.receiptSinceClose();
      waiting = c.waiting();
      ended = c.ended();
      inputs = new ArrayList<>(c.pendingInputs());
      for (var job : c.liveJobs()) {
        jobs.put(job.jobId(), job);
      }
      receipts = new ArrayList<>(c.pendingReceipts());
      gap = c.gapSeen();
      realigning = c.realigning();
      allowJump = c.allowStepJump();
      lastContinues = c.lastContinues();
    }

    LocalStepAction.Opening opening() {
      if (!inputs.isEmpty()) {
        return new LocalStepAction.Opening.SteerInputs(inputs);
      }
      if (closed == 0) {
        return new LocalStepAction.Opening.InitialInput();
      }
      return receipt
          ? new LocalStepAction.Opening.JobWakeup()
          : new LocalStepAction.Opening.Continuation();
    }

    void close(LocalStepAction.StepOutcome outcome, List<LocalStepAction> actions) {
      var close = closeStep(open, pending, session, outcome);
      actions.add(close);
      closed = open.number();
      lastContinues = close.continues();
      open = null;
      pending = null;
      receipt = false;
      for (var value : receipts) {
        actions.add(new LocalStepAction.WriteReceipt(value));
        receipt = true;
      }
      receipts.clear();
    }

    void job(LocalStepFrame.JobData data, List<LocalStepAction> actions) {
      var status = JobStatus.valueOf(data.status());
      if (status.isTerminal()) {
        jobs.remove(data.jobId());
        var value =
            new JobReceipt(
                data.jobId(),
                JobKind.valueOf(data.kind()),
                status,
                data.title(),
                data.callId(),
                null,
                data.report(),
                // 本地运行时对成功任务可能上报空串 error，回执以缺失表示没有错误。
                status == JobStatus.COMPLETED && "".equals(data.error()) ? null : data.error(),
                null,
                JobSource.NATIVE);
        if (open != null) {
          receipts.add(value);
        } else {
          actions.add(new LocalStepAction.WriteReceipt(value));
          receipt = true;
        }
      } else {
        var value =
            new JobView(
                data.jobId(),
                JobKind.valueOf(data.kind()),
                status,
                data.title(),
                data.callId(),
                data.model(),
                data.activity(),
                null,
                data.turns(),
                data.toolCalls(),
                null,
                Instant.parse(data.startedAt()).truncatedTo(ChronoUnit.MILLIS),
                null,
                null,
                data.stoppable(),
                JobSource.NATIVE);
        jobs.put(data.jobId(), value);
      }
    }

    LocalStepCheckpoint freeze(LocalStepFrame frame) {
      var live = new ArrayList<>(jobs.values());
      live.sort(Comparator.comparing(JobView::startedAt).thenComparing(JobView::jobId));
      return new LocalStepCheckpoint(
          frame.streamEpoch(),
          frame.seq(),
          gap,
          closed,
          inputs,
          receipt,
          waiting,
          pending,
          question,
          open,
          live,
          receipts,
          session,
          ended,
          lastContinues,
          realigning,
          allowJump,
          uncertainInputs);
    }
  }

  private LocalStepAction.CloseStep closeStep(
      LocalStepCheckpoint.OpenStep open,
      LocalStepFrame.Step value,
      LocalStepFrame.Session session,
      LocalStepAction.StepOutcome outcome) {
    var contents = contents(open);
    if (contents.isEmpty()) {
      contents = List.of(new TextMessageContent(""));
    }
    var results = new ArrayList<LocalStepAction.ToolOutcome>();
    for (AgentMessageContent content : contents) {
      if (content instanceof ToolCallMessageContent call) {
        var tool = open.tools().get(call.toolCallId());

        var mapped = toolView(tool, outcome);
        String output = mapped.resultText();
        ToolResultStatus status = mapped.status();
        results.add(
            new LocalStepAction.ToolOutcome(
                tool.streamEpoch(),
                tool.seq(),
                status,
                new ToolResultMessageContent(
                    tool.callId(),
                    tool.tool(),
                    "native",
                    List.of(new TextMessageContent(output)),
                    status != ToolResultStatus.SUCCEEDED,
                    mapped.detailsJson())));
      }
    }
    var context = value.context();
    var cost = value.cost();
    String model = value.model() == null && session != null ? session.model() : value.model();
    String effort = value.effort() == null && session != null ? session.effort() : value.effort();
    var nativeStep =
        new NativeStepMetadata(
            runtime,
            model,
            effort,
            context == null ? null : context.tokens(),
            context == null ? null : context.window(),
            cost == null ? null : new BigDecimal(cost.amount()),
            cost == null ? null : cost.currency(),
            Boolean.TRUE.equals(value.truncated()),
            open.gapBefore());
    var usage = value.usage();
    ModelUsage mappedUsage =
        usage == null
            ? null
            : new ModelUsage(
                usage.input(),
                usage.output(),
                usage.cacheRead(),
                usage.cacheWrite(),
                Map.of(),
                usage.reasoning(),
                null);
    return new LocalStepAction.CloseStep(
        contents,
        results,
        effort,
        nativeStep,
        mappedUsage,
        value.decodeMillis(),
        value.continues() && outcome == LocalStepAction.StepOutcome.COMPLETED,
        outcome,
        null,
        null);
  }

  static LocalStepView.Tool toolView(
      LocalStepFrame.Tool tool, LocalStepAction.StepOutcome outcome) {
    var details = HarnessJson.STRICT_DECIMAL.createObjectNode();
    details.put("kind", "native.tool");
    details.set("action", HarnessJson.STRICT_DECIMAL.valueToTree(tool.action()));
    if (tool.exitCode() != null) {
      details.put("exitCode", tool.exitCode());
    }
    if (tool.fileChanges() != null) {
      details.set("fileChanges", HarnessJson.STRICT_DECIMAL.valueToTree(tool.fileChanges()));
    }
    if (tool.output() != null) {
      details.put(
          "truncated", Boolean.TRUE.equals(tool.inputTruncated()) || tool.output().truncated());
      details.put("bytes", tool.output().bytes());
      details.put("images", tool.output().images());
    }
    if (Boolean.TRUE.equals(tool.inputTruncated())) {
      details.put("truncated", true);
    }
    boolean known = tool.state().equals("ended");
    String result =
        !known && outcome == LocalStepAction.StepOutcome.STOPPED
            ? "cancelled"
            : known && tool.result() != null ? tool.result() : "unknown";
    String output =
        !known
            ? (outcome == LocalStepAction.StepOutcome.STOPPED
                ? "Tool execution was cancelled."
                : "Tool result was not received (unknown).")
            : tool.output() == null ? "" : tool.output().text();
    ToolResultStatus status =
        switch (result) {
          case "ok" -> ToolResultStatus.SUCCEEDED;
          case "failed" -> ToolResultStatus.FAILED;
          case "cancelled" -> ToolResultStatus.CANCELLED;
          default -> ToolResultStatus.UNKNOWN;
        };
    return new LocalStepView.Tool(
        tool.callId(),
        tool.tool(),
        "native",
        arguments(tool.input()),
        null,
        !known && outcome == null ? null : status,
        !known && outcome == null ? null : output,
        details.toString());
  }

  /** Tool input as an object: native plain text is wrapped as {@code {"input": ...}}. */
  public static String arguments(String input) {
    JsonNode arguments = null;
    if (input != null) {
      try {
        arguments = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, input);
      } catch (JacksonException e) {
        /* Native input may be plain text and falls back to the wrapped input value. */
      }
    }
    if (arguments == null || !arguments.isObject()) {
      var wrapped = HarnessJson.STRICT_DECIMAL.createObjectNode();
      if (input != null) {
        wrapped.put("input", input);
      }
      arguments = wrapped;
    }
    return arguments.toString();
  }

  private static LocalStepCheckpoint.OpenStep append(
      LocalStepCheckpoint.OpenStep open, String kind, String value) {
    return new LocalStepCheckpoint.OpenStep(
        open.number(),
        LocalStepCheckpoint.Parts.append(
            open.contents(), new LocalStepCheckpoint.Part(kind, value)),
        open.tools(),
        open.gapBefore());
  }

  private static LocalStepFrame.Tool merge(LocalStepFrame.Tool a, LocalStepFrame.Tool b) {
    if (a == null) {
      return b;
    }
    return new LocalStepFrame.Tool(
        b.streamEpoch(),
        b.seq(),
        b.step(),
        b.callId(),
        b.state(),
        b.tool(),
        b.action(),
        b.input() == null ? a.input() : b.input(),
        b.inputTruncated() == null ? a.inputTruncated() : b.inputTruncated(),
        b.result() == null ? a.result() : b.result(),
        b.output() == null ? a.output() : b.output(),
        b.exitCode() == null ? a.exitCode() : b.exitCode(),
        b.fileChanges() == null ? a.fileChanges() : b.fileChanges());
  }

  /** Materializes ordered history contents only when explicitly requested or closing a step. */
  public static List<AgentMessageContent> contents(LocalStepCheckpoint.OpenStep open) {
    if (open.contents() == null) {
      return List.of();
    }
    var result = new ArrayList<AgentMessageContent>();
    String kind = null;
    var text = new StringBuilder();
    for (var part : open.contents().ordered()) {
      if (!part.kind().equals(kind) || part.kind().equals("tool")) {
        flush(result, kind, text);
        kind = part.kind();
      }
      if (kind.equals("tool")) {
        var tool = open.tools().get(part.value());
        result.add(
            new ToolCallMessageContent(
                tool.callId(), tool.tool(), "native", arguments(tool.input())));
      } else {
        text.append(part.value());
      }
    }
    flush(result, kind, text);
    return List.copyOf(result);
  }

  private static void flush(List<AgentMessageContent> result, String kind, StringBuilder text) {
    if (kind != null && !kind.equals("tool")) {
      result.add(
          kind.equals("text")
              ? new TextMessageContent(text.toString())
              : new ThinkingMessageContent(text.toString()));
    }
    text.setLength(0);
  }

  private static String historyErrorCode(String code) {
    if (code == null || code.isBlank()) {
      return "LOCAL_TURN_FAILED";
    }
    String normalized = code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
    if (!normalized.matches("[A-Z][A-Z0-9_]*")) {
      normalized = "LOCAL_" + normalized;
    }
    return normalized.substring(0, Math.min(AssistantError.CODE_MAX_LENGTH, normalized.length()));
  }

  private static String historyErrorMessage(String message) {
    return message == null || message.isBlank() ? "Local execution failed." : message;
  }

  private static LocalStepProtocol.ProtocolException protocol(String message) {
    return new LocalStepProtocol.ProtocolException(message);
  }
}
