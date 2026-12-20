package fun.fengwk.kkstudio.web.environment;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentSkillsRoutingService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsRequestDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsResultDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;

import java.util.List;
import java.util.UUID;

/** Owner-only Environment local runtime probing and skills management HTTP API. */
@RestController
public class EnvironmentLocalResourcesController {

  private final EnvironmentAccessQuery access;
  private final EnvironmentHostQueries hosts;
  private final EnvironmentSkillsRoutingService skills;

  public EnvironmentLocalResourcesController(
      EnvironmentAccessQuery access,
      EnvironmentHostQueries hosts,
      EnvironmentSkillsRoutingService skills) {
    this.access = access;
    this.hosts = hosts;
    this.skills = skills;
  }

  /** Probe every supported Local runtime through the current READY Daemon. */
  @GetMapping("/api/platform/environments/{environmentId}/local-runtimes")
  public ResponseEntity<List<EnvironmentLocalRuntimeDTO>> listLocalRuntimes(
      @PathVariable UUID environmentId, StudioPrincipal principal) {
    requireActiveOwner(environmentId, principal);
    var stamp =
        hosts
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(() -> EnvironmentHostQueries.unavailable("Environment is not READY"));
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(hosts.localRuntimes(stamp));
  }

  /** Run one skills management action on the Environment card. */
  @PostMapping("/api/platform/environments/{environmentId}/skills")
  public ResponseEntity<EnvironmentSkillsResultDTO> manageSkills(
      @PathVariable UUID environmentId,
      @RequestBody EnvironmentSkillsRequestDTO request,
      StudioPrincipal principal) {
    requireActiveOwner(environmentId, principal);
    EnvironmentSkillsResultDTO result = skills.execute(EnvironmentId.of(environmentId), request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }

  private void requireActiveOwner(UUID environmentId, StudioPrincipal principal) {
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
