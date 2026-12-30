package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;

/** Published host attachment: only its reference is durable, never its media bytes. */
public record TempFileMessageContent(Long receiptId, String name, String relativePath)
    implements AgentMessageContent {
  public TempFileMessageContent {
    if (receiptId != null && receiptId <= 0) {
      throw new IllegalArgumentException("receiptId must be positive");
    }
    Objects.requireNonNull(receiptId, "receiptId");
    if (name == null
        || name.isBlank()
        || relativePath == null
        || !relativePath.startsWith(".kk-studio/temp/")) {
      throw new IllegalArgumentException("Invalid managed Temp reference");
    }
  }
}
