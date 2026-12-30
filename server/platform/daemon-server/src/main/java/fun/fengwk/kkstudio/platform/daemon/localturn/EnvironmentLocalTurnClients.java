package fun.fengwk.kkstudio.platform.daemon.localturn;

import java.util.Optional;

/** Resolves the current READY local-turn client for an environment on this owner node. */
@FunctionalInterface
public interface EnvironmentLocalTurnClients {
  Optional<EnvironmentLocalTurnClient> localTurn(Long environmentId);
}
