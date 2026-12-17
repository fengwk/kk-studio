package fun.fengwk.kkstudio.platform.environment.dto;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

/** Shared live status projection used by environment summaries and narrow environment views. */
public record EnvironmentSummaryStatus(
    EnvironmentStatus status, boolean ready, @Nullable Instant statusExpiresAt) {
  public static EnvironmentSummaryStatus offline() {
    return new EnvironmentSummaryStatus(EnvironmentStatus.OFFLINE, false, null);
  }
}
