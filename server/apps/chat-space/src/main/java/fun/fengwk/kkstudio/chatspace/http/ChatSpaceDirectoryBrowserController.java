package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;

import java.util.UUID;

/**
 * Shares and membership may change during the host round trip. Do not hold a transaction while
 * waiting.
 */
@RestController
public class ChatSpaceDirectoryBrowserController {
  private final ChatSpaceAccess access;
  private final EnvironmentHostQueries hosts;

  public ChatSpaceDirectoryBrowserController(ChatSpaceAccess access, EnvironmentHostQueries hosts) {
    this.access = access;
    this.hosts = hosts;
  }

  @PostMapping("/api/chat-spaces/{spaceId}/environments/{environmentId}/directories")
  public ResponseEntity<HostDirectoryPage> directories(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID environmentId,
      @RequestBody HostDirectoryQuery query) {
    requireAccess(actor.userId(), spaceId, environmentId);
    var stamp =
        hosts
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(
                () -> DomainException.conflict("ENVIRONMENT_OFFLINE", "Environment is offline"));
    var page = hosts.directories(stamp, query);
    requireAccess(actor.userId(), spaceId, environmentId);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
  }

  private void requireAccess(UUID user, UUID space, UUID environment) {
    if (!access.canUseEnv(user, environment, space)) {
      throw DomainException.notFound("environment", "Environment not available in this space");
    }
  }
}
