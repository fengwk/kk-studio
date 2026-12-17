package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;
import java.util.UUID;

/** Request-only attachment proof. Admission must consume it before persistence. */
public record TempReceiptMessageContent(UUID receiptId) implements AgentMessageContent {
  public TempReceiptMessageContent {
    Objects.requireNonNull(receiptId, "receiptId");
  }
}
