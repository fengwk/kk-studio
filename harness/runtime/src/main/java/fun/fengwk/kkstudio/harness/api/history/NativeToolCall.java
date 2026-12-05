package fun.fengwk.kkstudio.harness.api.history;

import java.util.List;
import java.util.Objects;

/** A native CLI tool operation recorded as assistant history, not a Harness tool invocation. */
public record NativeToolCall(
    String toolName,
    String input,
    String output,
    String status,
    Integer exitCode,
    List<String> fileChanges) {

  public NativeToolCall {
    toolName = requireNonBlank(toolName, "toolName");
    input = Objects.requireNonNull(input, "input");
    status = requireNonBlank(status, "status");
    fileChanges = List.copyOf(Objects.requireNonNull(fileChanges, "fileChanges"));
    for (String fileChange : fileChanges) {
      Objects.requireNonNull(fileChange, "fileChanges element");
    }
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
