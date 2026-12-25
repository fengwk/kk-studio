package fun.fengwk.kkstudio.platform.daemon;

import java.util.Objects;

/** Current connection's most recent failure for a capability configuration. */
public record DaemonCapabilityConfigurationStatus(
    String capability, DaemonCapabilityConfigurationError error) {

  public DaemonCapabilityConfigurationStatus {
    capability = Objects.requireNonNull(capability, "capability");
    if (capability.isEmpty()) {
      throw new IllegalArgumentException("capability must not be empty");
    }
  }
}
