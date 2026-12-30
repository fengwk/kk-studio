package fun.fengwk.kkstudio.platform.events;

import java.util.Objects;

/** Signals that space access projections may change after an account is re-enabled. */
public record PlatformAccountEnabledEvent(Long userId) {
  public PlatformAccountEnabledEvent {
    Objects.requireNonNull(userId, "userId");
  }
}
