package fun.fengwk.kkstudio.platform.account.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record CliConfirmationDTO(
    String operation,
    String targetId,
    String name,
    @Nullable String recipientId,
    @Nullable Boolean lastBranch,
    Instant expiresAt) {
  public record Request(String name) {}

  public record Approved(String confirmation) {
    @Override
    public String toString() {
      return "Approved[redacted]";
    }
  }
}
