package fun.fengwk.kkstudio.platform.harness.access;

import java.util.Optional;
import java.util.UUID;

/** Platform authorization port. Empty means this execution is not currently authorized. */
@FunctionalInterface
public interface ExecutionLookup {
  Optional<Execution> find(UUID executionId);

  record Execution(
      UUID turnId,
      UUID actor,
      UUID session,
      UUID rootThread,
      UUID space,
      UUID environment,
      String cwd) {}
}
