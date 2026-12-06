package fun.fengwk.kkstudio.harness.api.history;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Portable Local history facts. No native strings, identifiers or host paths are persisted here.
 */
public record LocalHistorySummary(
    boolean sharedContextInjected, int nativeToolCallCount, List<NativeToolSummary> nativeTools) {
  public static final int MAX_TOOLS = 16;

  public LocalHistorySummary {
    nativeTools = List.copyOf(nativeTools);
    if (sharedContextInjected
        ? nativeToolCallCount != 0 || !nativeTools.isEmpty()
        : nativeToolCallCount <= 0
            || nativeTools.size() != Math.min(nativeToolCallCount, MAX_TOOLS)) {
      throw new IllegalArgumentException("Invalid native tool summary count");
    }
  }

  public record NativeToolSummary(
      Tool toolName,
      Presence inputSummary,
      Presence outputSummary,
      Status status,
      @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable Integer exitCode,
      int fileChangeCount) {
    public NativeToolSummary {
      Objects.requireNonNull(toolName, "toolName");
      Objects.requireNonNull(inputSummary, "inputSummary");
      Objects.requireNonNull(outputSummary, "outputSummary");
      Objects.requireNonNull(status, "status");
      if (fileChangeCount < 0) {
        throw new IllegalArgumentException("Invalid native file change count");
      }
    }
  }

  public enum Tool {
    SHELL,
    BASH,
    POWERSHELL,
    READ,
    WRITE,
    EDIT,
    GLOB,
    GREP,
    APPLY_PATCH,
    MCP,
    OTHER
  }

  public enum Presence {
    NOT_RECORDED,
    EMPTY,
    RECORDED
  }

  public enum Status {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    UNKNOWN
  }
}
