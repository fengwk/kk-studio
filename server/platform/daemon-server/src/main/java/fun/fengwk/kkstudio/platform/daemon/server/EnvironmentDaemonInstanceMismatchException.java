package fun.fengwk.kkstudio.platform.daemon.server;

/** The selected local READY session belongs to a different Daemon process instance. */
public final class EnvironmentDaemonInstanceMismatchException extends RuntimeException {
  public EnvironmentDaemonInstanceMismatchException() {
    super("Environment Daemon instance changed");
  }
}
