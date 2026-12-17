package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;

import java.util.Objects;

/** A Driver-declared Work target for Runtime to request in the current transaction. */
public record DriverWorkRequest(WorkTarget target, EnvironmentId requiredEnvironmentId) {

  public DriverWorkRequest {
    target = Objects.requireNonNull(target, "target");
    if (requiredEnvironmentId != null && !target.type().environmentAffinity()) {
      throw new IllegalArgumentException(
          "requiredEnvironmentId must be null for target type " + target.type());
    }
  }
}
