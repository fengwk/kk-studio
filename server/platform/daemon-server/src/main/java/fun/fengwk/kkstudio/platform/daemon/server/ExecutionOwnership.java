package fun.fengwk.kkstudio.platform.daemon.server;

/** Checks the executing principal against the target environment at dispatch time. */
@FunctionalInterface
public interface ExecutionOwnership {
  boolean ownsEnvironment(Long executionId, Long controlId, Long environmentId);
}
