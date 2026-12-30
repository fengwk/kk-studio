package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

/** Queries durable platform evidence that an execution exit was already accepted. */
@FunctionalInterface
public interface ExecutionExitReceiptLookup {

  /**
   * The decimal wire invocation ID is the remote execution ID; only a durable acceptance returns
   * true.
   */
  boolean isAcknowledged(EnvironmentId environmentId, Long remoteExecutionId);
}
