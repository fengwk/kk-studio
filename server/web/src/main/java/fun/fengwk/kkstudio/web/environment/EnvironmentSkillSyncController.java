package fun.fengwk.kkstudio.web.environment;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;

import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/platform/environments/{environmentId}")
public class EnvironmentSkillSyncController {
  private final EnvironmentAccessQuery access;
  private final EnvironmentHostQueries hosts;
  private final SkillRelay relay;

  @GetMapping("/installed-skills")
  public List<InstalledSkillDTO> installedSkills(
      @PathVariable UUID environmentId, StudioPrincipal principal) {
    return relay.installed(ready(environmentId, principal)).stream()
        .map(InstalledSkillDTO::of)
        .toList();
  }

  @PostMapping("/sync-skills")
  public List<InstalledSkillDTO> syncSkills(
      @PathVariable UUID environmentId, StudioPrincipal principal) {
    return relay.sync(ready(environmentId, principal), List.of(), true).stream()
        .map(InstalledSkillDTO::of)
        .toList();
  }

  private HostStamp ready(UUID id, StudioPrincipal principal) {
    EnvironmentOwnership.require(access, id, principal);
    return hosts
        .ready(EnvironmentId.of(id))
        .orElseThrow(() -> EnvironmentHostQueries.unavailable("Environment is not READY"));
  }
}
