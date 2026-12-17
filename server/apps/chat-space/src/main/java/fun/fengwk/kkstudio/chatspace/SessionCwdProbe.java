package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

/** Checks a logical cwd after the caller has authorized access to its Environment. */
@Service
public class SessionCwdProbe {
  private final EnvironmentHostQueries queries;

  public SessionCwdProbe(EnvironmentHostQueries queries) {
    this.queries = queries;
  }

  public HostStamp probe(EnvironmentId environment, String cwd) {
    if (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
        && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS)) {
      throw invalidCwd();
    }
    var stamp =
        queries
            .ready(environment)
            .orElseThrow(
                () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
    try {
      if (!queries.directory(stamp, cwd, DirectoryUse.SESSION_CREATE)) {
        throw invalidCwd();
      }
    } catch (DomainException failure) {
      if ("HOST_CWD_PROBE_FAILED".equals(failure.reason())) {
        throw DomainException.conflict("CWD_PROBE_FAILED", "Could not check the working directory");
      }
      throw failure;
    }
    return stamp;
  }

  public void requireCurrent(HostStamp stamp) {
    queries.requireCurrent(stamp);
  }

  private static DomainException invalidCwd() {
    return DomainException.validation("cwd", "Expected an existing absolute directory");
  }
}
