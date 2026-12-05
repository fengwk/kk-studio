package fun.fengwk.kkstudio.platform.daemon.ide;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Optional;

/** Provides the current local IDE data stream for a running environment. */
@FunctionalInterface
public interface EnvironmentIdeStreams {
  Optional<EnvironmentIdeStream> local(EnvironmentId environmentId);
}
