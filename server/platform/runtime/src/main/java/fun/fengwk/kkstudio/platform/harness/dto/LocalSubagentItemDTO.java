package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

/** {@code text} is set for text and thinking, {@code tool} for a tool call. */
public record LocalSubagentItemDTO(
    int index, Kind kind, @Nullable String text, @Nullable LocalSubagentToolDTO tool) {
  public enum Kind {
    TEXT,
    THINKING,
    TOOL
  }
}
