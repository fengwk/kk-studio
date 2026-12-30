package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;

/** Request-only attachment proof. Admission must consume it before persistence. */
public record TempReceiptMessageContent(Long receiptId) implements AgentMessageContent {
  public TempReceiptMessageContent {
    if (receiptId != null && receiptId <= 0) {
      throw new IllegalArgumentException("receiptId must be positive");
    }
    Objects.requireNonNull(receiptId, "receiptId");
  }
}
