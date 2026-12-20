package fun.fengwk.kkstudio.web.environment;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;

import java.util.UUID;

/** Management endpoints must not expose host inventory through shared execution grants. */
final class EnvironmentOwnership {
  private EnvironmentOwnership() {}

  static void require(
      EnvironmentAccessQuery access, UUID environmentId, StudioPrincipal principal) {
    access
        .find(environmentId)
        .filter(
            state ->
                state.ownerUserId().equals(principal.userId())
                    && !state.deleted()
                    && state.ownerEnabled())
        .orElseThrow(() -> DomainException.notFound("environment"));
  }
}
