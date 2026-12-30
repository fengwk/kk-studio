package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;

/** Proves installed runtime capability, not the existence of any native session history. */
@Component
public final class LocalTurnPreparation {
  private final EnvironmentHostQueries queries;

  public LocalTurnPreparation(EnvironmentHostQueries queries) {
    this.queries = queries;
  }

  public RuntimeProbe.Available probe(HostStamp stamp, String runtime) {
    return switch (queries.runtime(stamp, runtime)) {
      case RuntimeProbe.Available available -> available;
      case RuntimeProbe.Unsupported ignored -> throw DomainException.conflict(
          "LOCAL_RUNTIME_UNSUPPORTED",
          "Local runtime is not installed or supported on the selected Environment");
    };
  }
}
