package fun.fengwk.kkstudio.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.util.UUID;

@RestController
public class StudioDeploymentController {
  private final StudioNoiseKeys identity;

  public StudioDeploymentController(StudioNoiseKeys identity) {
    this.identity = identity;
  }

  public record StudioDeploymentDTO(UUID deploymentId) {}

  @GetMapping("/api/auth/deployment")
  public StudioDeploymentDTO deployment(StudioPrincipal principal) {
    return new StudioDeploymentDTO(identity.deploymentId());
  }
}
