package fun.fengwk.kkstudio.harness.local;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Pure bridge-step projection; scheduling and persistence belong to callers. */
public final class LocalStepProjector {
  private final UUID executionId;
  private final String runtime;

  public LocalStepProjector(UUID executionId, String runtime) {
    this.executionId = Objects.requireNonNull(executionId, "executionId");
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
    if ((checkpoint.streamEpoch() != null && !checkpoint.streamEpoch().equals(frame.streamEpoch()))
        || frame.seq() != checkpoint.lastSeq() + 1) {
      throw new UnsupportedOperationException("Gap projection belongs to C2-b");
    }
    if (checkpoint.ended()) {
      throw protocol("Execution already ended");
    }
    var actions = new ArrayList<LocalStepAction>();
    var session = checkpoint.nativeSession();
    var open = checkpoint.openStep();
    var openings = checkpoint.nextOpening();
    int closed = checkpoint.lastClosedStep();
    if (frame instanceof LocalStepFrame.Session value) {
      if (session != null || checkpoint.lastSeq() != 0) {
        throw protocol("Unexpected session");
      }
      session = value;
    } else {
      if (session == null) {
        throw protocol("Missing session");
      }
      int number;
      if (frame instanceof LocalStepFrame.Text value) {
        number = value.step();
      } else if (frame instanceof LocalStepFrame.Thinking value) {
        number = value.step();
      } else if (frame instanceof LocalStepFrame.Tool value) {
        number = value.step();
      } else if (frame instanceof LocalStepFrame.Step value) {
        number = value.step();
      } else {
        throw new UnsupportedOperationException("Frame projection belongs to C2-b");
      }
      if (number != closed + 1 || (open != null && number != open.number())) {
        throw protocol("Non-contiguous step");
      }
      if (open == null) {
        if (openings.isEmpty()) {
          throw protocol("Missing step opening");
        }
        actions.add(new LocalStepAction.OpenStep(number, openings.getFirst()));
        openings = List.copyOf(openings.subList(1, openings.size()));
        open = new LocalStepCheckpoint.OpenStep(number, null, Map.of());
      }
      if (frame instanceof LocalStepFrame.Text value) {
        open = append(open, "text", value.text());
      } else if (frame instanceof LocalStepFrame.Thinking value) {
        open = append(open, "thinking", value.text());
      } else if (frame instanceof LocalStepFrame.Tool value) {
        var previous = open.tools().get(value.callId());
        if (previous == null) {
          open = append(open, "tool", value.callId());
        }
        var tools = new LinkedHashMap<>(open.tools());
        tools.put(value.callId(), merge(previous, value));
        open = new LocalStepCheckpoint.OpenStep(number, open.contents(), tools);
      } else if (frame instanceof LocalStepFrame.Step value) {
        var contents = contents(open);
        var results = new ArrayList<LocalStepAction.ToolOutcome>();
        for (AgentMessageContent content : contents) {
          if (content instanceof ToolCallMessageContent call) {
            var tool = open.tools().get(call.toolCallId());

            var details = HarnessJson.STRICT_DECIMAL.createObjectNode();
            details.put("kind", "native.tool");
            details.set("action", HarnessJson.STRICT_DECIMAL.valueToTree(tool.action()));
            if (tool.exitCode() != null) {
              details.put("exitCode", tool.exitCode());
            }
            if (tool.fileChanges() != null) {
              details.set(
                  "fileChanges", HarnessJson.STRICT_DECIMAL.valueToTree(tool.fileChanges()));
            }
            if (tool.output() != null) {
              details.put(
                  "truncated",
                  Boolean.TRUE.equals(tool.inputTruncated()) || tool.output().truncated());
              details.put("bytes", tool.output().bytes());
              details.put("images", tool.output().images());
            }
            if (Boolean.TRUE.equals(tool.inputTruncated())) {
              details.put("truncated", true);
            }
            boolean known = tool.state().equals("ended");
            String result = known && tool.result() != null ? tool.result() : "unknown";
            String output =
                !known ? "未收到工具结果（unknown）" : tool.output() == null ? "" : tool.output().text();
            results.add(
                new LocalStepAction.ToolOutcome(
                    LocalStepProtocol.invocationId(executionId, tool.callId()),
                    switch (result) {
                      case "ok" -> ToolResultStatus.SUCCEEDED;
                      case "failed" -> ToolResultStatus.FAILED;
                      case "cancelled" -> ToolResultStatus.CANCELLED;
                      default -> ToolResultStatus.UNKNOWN;
                    },
                    new ToolResultMessageContent(
                        tool.callId(),
                        tool.tool(),
                        "native",
                        List.of(new TextMessageContent(output)),
                        !result.equals("ok"),
                        details.toString())));
          }
        }
        var context = value.context();
        var cost = value.cost();
        String model = value.model() == null ? session.model() : value.model();
        String effort = value.effort() == null ? session.effort() : value.effort();
        var nativeStep =
            new NativeStepMetadata(
                runtime,
                model,
                effort,
                context == null ? null : context.tokens(),
                context == null ? null : context.window(),
                cost == null ? null : new BigDecimal(cost.amount()),
                cost == null ? null : cost.currency());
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
        actions.add(
            new LocalStepAction.CloseStep(
                number,
                contents,
                results,
                model,
                effort,
                nativeStep,
                mappedUsage,
                value.decodeMillis(),
                Boolean.TRUE.equals(value.truncated()),
                value.continues(),
                LocalStepAction.StepOutcome.COMPLETED,
                null,
                null));
        closed = number;
        open = null;
        if (value.continues()) {
          var next = new ArrayList<>(openings);
          next.add(new LocalStepAction.Opening.Continuation());
          openings = List.copyOf(next);
        }
      }
    }
    return new Projection(
        new LocalStepCheckpoint(
            frame.streamEpoch(),
            frame.seq(),
            checkpoint.gapSeen(),
            closed,
            openings,
            open,
            checkpoint.liveJobs(),
            checkpoint.pendingReceipts(),
            session,
            false),
        actions);
  }

  private static LocalStepCheckpoint.OpenStep append(
      LocalStepCheckpoint.OpenStep open, String kind, String value) {
    return new LocalStepCheckpoint.OpenStep(
        open.number(),
        LocalStepCheckpoint.Parts.append(
            open.contents(), new LocalStepCheckpoint.Part(kind, value)),
        open.tools());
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
        String input = tool.input();
        JsonNode arguments = null;
        if (input != null) {
          try {
            arguments = HarnessJson.STRICT_DECIMAL.readTree(input);
          } catch (JacksonException e) {
            /* Native tools may use plain text input. */
          }
        }
        if (arguments == null || !arguments.isObject()) {
          var wrapped = HarnessJson.STRICT_DECIMAL.createObjectNode();
          if (input != null) {
            wrapped.put("input", input);
          }
          arguments = wrapped;
        }
        result.add(
            new ToolCallMessageContent(tool.callId(), tool.tool(), "native", arguments.toString()));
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

  private static LocalStepProtocol.ProtocolException protocol(String message) {
    return new LocalStepProtocol.ProtocolException(message);
  }
}
