package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;

/** Handles one execution-scoped CLI call received from an authenticated Environment Daemon. */
@FunctionalInterface
public interface ExecutionCallHandler {

  ExecutionResult handle(EnvironmentId environmentId, ExecutionCall call);
}
