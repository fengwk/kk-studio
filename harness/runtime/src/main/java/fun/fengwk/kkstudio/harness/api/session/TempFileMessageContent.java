package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;
import java.util.UUID;

/** Published host attachment: only its reference is durable, never its media bytes. */
public record TempFileMessageContent(UUID receiptId, String name, String relativePath)
    implements AgentMessageContent {
  public TempFileMessageContent {
    Objects.requireNonNull(receiptId, "receiptId");
    if (name == null
        || name.isBlank()
        || relativePath == null
        || !relativePath.startsWith(".kk-studio/temp/")) {
      throw new IllegalArgumentException("Invalid managed Temp reference");
    }
  }
}
