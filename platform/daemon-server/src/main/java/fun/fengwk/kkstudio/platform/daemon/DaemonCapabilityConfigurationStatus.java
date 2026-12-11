package fun.fengwk.kkstudio.platform.daemon;

import java.util.Objects;

/** Current connection's applied revision and most recent failure for a capability configuration. */
public record DaemonCapabilityConfigurationStatus(
    String capability, Long appliedVersion, DaemonCapabilityConfigurationError error) {

  public DaemonCapabilityConfigurationStatus {
    capability = Objects.requireNonNull(capability, "capability");
    if (capability.isEmpty()) {
      throw new IllegalArgumentException("capability must not be empty");
    }
    if (appliedVersion != null && appliedVersion < 0L) {
      throw new IllegalArgumentException("appliedVersion must be non-negative");
    }
  }
}
