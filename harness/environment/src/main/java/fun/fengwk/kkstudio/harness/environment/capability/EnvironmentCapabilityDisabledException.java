package fun.fengwk.kkstudio.harness.environment.capability;

/** A READY Daemon explicitly refused a capability because it did not advertise it. */
public final class EnvironmentCapabilityDisabledException
    extends EnvironmentCapabilityUnavailableException {

  public static final String MESSAGE =
      "This Environment's Daemon does not support this tool. "
          + "Upgrade the Daemon; no fallback is available.";

  public EnvironmentCapabilityDisabledException() {
    super(MESSAGE);
  }
}
