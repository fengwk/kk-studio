package fun.fengwk.kkstudio.platform.daemon;

import java.util.Objects;

/** Stable rule failure for one attempted capability configuration revision. */
public record DaemonCapabilityConfigurationError(long version, String code, String field) {

  public DaemonCapabilityConfigurationError {
    if (version < 0L) {
      throw new IllegalArgumentException("version must be non-negative");
    }
    code = Objects.requireNonNull(code, "code");
    if (code.isEmpty()) {
      throw new IllegalArgumentException("code must not be empty");
    }
  }
}
