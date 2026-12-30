package fun.fengwk.kkstudio.harness.local;

import com.fasterxml.jackson.annotation.JsonFormat;

import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Immutable snapshot of the local runtime configuration and user input accepted for one turn. */
public record LocalTurnPlan(
    String runtime,
    String model,
    String effort,
    String nativeAgent,
    List<String> launchArgs,
    String cwd,
    String nativeSessionId,
    String freshSessionPrefix,
    String appendSystemPrompt,
    List<Input> inputs,
    boolean compact) {

  public LocalTurnPlan {
    runtime = normalize(runtime);
    model = normalize(model);
    effort = normalize(effort);
    nativeAgent = normalize(nativeAgent);
    launchArgs = launchArgs == null ? List.of() : List.copyOf(launchArgs);
    cwd = normalize(cwd);
    nativeSessionId = normalize(nativeSessionId);
    freshSessionPrefix = normalize(freshSessionPrefix);
    appendSystemPrompt = normalize(appendSystemPrompt);
    inputs = inputs == null ? List.of() : List.copyOf(inputs);
    if (compact
        && (nativeSessionId.isBlank() || !freshSessionPrefix.isEmpty() || !inputs.isEmpty())) {
      throw new IllegalArgumentException("Local compaction requires only a resumed session");
    }
  }

  /** Converts supported durable input content to a stable, polymorphism-free snapshot. */
  public static Input input(AgentMessageContent content) {
    Objects.requireNonNull(content, "content");
    if (content instanceof TextMessageContent text) {
      return new Input(InputType.TEXT, null, null, text.text());
    }
    if (content instanceof TempFileMessageContent temp) {
      return new Input(InputType.TEMP, temp.receiptId(), null, temp.relativePath());
    }
    if (content instanceof ResourceMessageContent resource) {
      return new Input(InputType.RESOURCE, null, resource.fileToken(), resource.name());
    }
    return null;
  }

  private static String normalize(String value) {
    return value == null ? "" : value;
  }

  public enum InputType {
    TEXT,
    TEMP,
    RESOURCE
  }

  /** Local-specific input reference that avoids Jackson polymorphic serialization. */
  public record Input(
      InputType type,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long receiptId,
      UUID fileToken,
      String value) {
    public Input {
      type = Objects.requireNonNull(type, "type");
      value = Objects.requireNonNull(value, "value");
      boolean valid =
          switch (type) {
            case TEXT -> receiptId == null && fileToken == null;
            case TEMP -> receiptId != null
                && receiptId > 0
                && fileToken == null
                && !value.isBlank();
            case RESOURCE -> receiptId == null && fileToken != null && !value.isBlank();
          };
      if (!valid) {
        throw new IllegalArgumentException("Invalid Local input reference for " + type);
      }
    }
  }
}
