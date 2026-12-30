package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

/** Coordinates ChatSpace authorization with a directory query on the current host. */
@Service
public class ChatSpaceDirectoryBrowser {
  private final SpaceAccess access;
  private final EnvironmentHostQueries hosts;

  public ChatSpaceDirectoryBrowser(SpaceAccess access, EnvironmentHostQueries hosts) {
    this.access = access;
    this.hosts = hosts;
  }

  /** The host round trip is outside both authorization read transactions. */
  public HostDirectoryPage directories(
      Long actor, Long spaceId, Long environmentId, HostDirectoryQuery query) {
    requireAccess(actor, spaceId, environmentId);
    var stamp =
        hosts
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(
                () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
    var page = hosts.directories(stamp, query);
    requireAccess(actor, spaceId, environmentId);
    return page;
  }

  private void requireAccess(Long actor, Long spaceId, Long environmentId) {
    if (!access.canUseEnv(actor, environmentId, spaceId)) {
      throw DomainException.notFound("environment", "Environment not available in this space");
    }
  }
}
