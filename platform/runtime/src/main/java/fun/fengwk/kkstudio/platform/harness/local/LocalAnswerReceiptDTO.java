package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;

/** The durable outcome of one request, not a promise that native delivery has completed. */
public record LocalAnswerReceiptDTO(
    String requestId, String questionId, Status status, @Nullable String resultCode) {
  public enum Status {
    UNANSWERED,
    PENDING,
    ACCEPTED,
    REJECTED,
    UNKNOWN
  }
}
