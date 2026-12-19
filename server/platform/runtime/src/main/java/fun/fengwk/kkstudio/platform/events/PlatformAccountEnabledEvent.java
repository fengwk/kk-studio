package fun.fengwk.kkstudio.platform.events;

import java.util.Objects;
import java.util.UUID;

/** Signals that space access projections may change after an account is re-enabled. */
public record PlatformAccountEnabledEvent(UUID userId) {
  public PlatformAccountEnabledEvent {
    Objects.requireNonNull(userId, "userId");
  }
}
