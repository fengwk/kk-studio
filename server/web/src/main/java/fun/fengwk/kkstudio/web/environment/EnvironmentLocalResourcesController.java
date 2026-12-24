package fun.fengwk.kkstudio.web.environment;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;

import java.util.List;
import java.util.UUID;

/** Owner-only Environment local runtime probing HTTP API. */
@RestController
public class EnvironmentLocalResourcesController {

  private final EnvironmentAccessQuery access;
  private final EnvironmentHostQueries hosts;

  public EnvironmentLocalResourcesController(
      EnvironmentAccessQuery access, EnvironmentHostQueries hosts) {
    this.access = access;
    this.hosts = hosts;
  }

  /** Probe every supported Local runtime through the current READY Daemon. */
  @GetMapping("/api/platform/environments/{environmentId}/local-runtimes")
  public ResponseEntity<List<EnvironmentLocalRuntimeDTO>> listLocalRuntimes(
      @PathVariable UUID environmentId, StudioPrincipal principal) {
    EnvironmentOwnership.require(access, environmentId, principal);
    var stamp =
        hosts
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(() -> EnvironmentHostQueries.unavailable("Environment is not READY"));
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(hosts.localRuntimes(stamp));
  }
}
