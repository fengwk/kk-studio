package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.UUID;

/** Probes the authorized Fork destination and returns its host evidence for final admission. */
@Component
public final class SessionDirectoryProbe {
  private final EnvironmentHostQueries queries;

  public SessionDirectoryProbe(EnvironmentHostQueries queries) {
    this.queries = queries;
  }

  public HostStamp requireDirectory(UUID environmentId, String cwd) {
    var stamp =
        queries
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(() -> DomainException.inUse("environment", "Environment is not READY"));
    if (!queries.directory(stamp, cwd, DirectoryUse.FORK)) {
      throw DomainException.validation("cwd", "Expected an existing readable directory");
    }
    return stamp;
  }

  public void requireCurrent(HostStamp stamp) {
    queries.requireCurrent(stamp);
  }
}
