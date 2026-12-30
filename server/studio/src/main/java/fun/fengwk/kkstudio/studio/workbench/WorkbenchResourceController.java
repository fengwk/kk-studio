package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.SpaceResourceProjection;
import fun.fengwk.kkstudio.studio.dto.SpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceEnvironmentDTO;

import java.util.List;

@RestController
@RequestMapping("/api/workbench")
public class WorkbenchResourceController {
  private final SpaceResourceProjection resources;

  public WorkbenchResourceController(SpaceResourceProjection resources) {
    this.resources = resources;
  }

  @GetMapping("/environments")
  public List<SpaceEnvironmentDTO> environments(StudioPrincipal actor) {
    return resources.environments(actor.userId());
  }

  @GetMapping("/agents")
  public List<SpaceAgentDTO> agents(StudioPrincipal actor) {
    return resources.agents(actor.userId());
  }
}
