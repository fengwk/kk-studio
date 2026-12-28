package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** One native tool call of a subagent; {@code result} and {@code output} arrive when it ends. */
public record LocalSubagentToolDTO(
    String callId,
    String tool,
    String state,
    Action action,
    @Nullable String input,
    @Nullable Boolean inputTruncated,
    @Nullable String result,
    @Nullable Output output,
    @Nullable Integer exitCode,
    @Nullable List<FileChange> fileChanges) {

  public record Action(
      String kind,
      @Nullable String target,
      @Nullable List<String> paths,
      @Nullable String command,
      @Nullable String description) {}

  public record Output(String text, int images, boolean truncated, long bytes) {}

  public record FileChange(String path, String status) {}
}
