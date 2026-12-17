package fun.fengwk.kkstudio.platform.events;

import java.util.Objects;
import java.util.UUID;

/**
 * Post-commit domain event emitted when a disabled Studio account is re-enabled so downstream
 * schedulers can re-arm parked work without mutating user intent.
 */
public record PlatformAccountEnabledEvent(UUID userId) {
  public PlatformAccountEnabledEvent {
    Objects.requireNonNull(userId, "userId");
  }
}
