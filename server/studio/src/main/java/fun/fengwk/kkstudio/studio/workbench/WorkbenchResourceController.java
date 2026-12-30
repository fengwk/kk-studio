package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.ChatSpaceResourceProjection;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceEnvironmentDTO;

import java.util.List;

@RestController
@RequestMapping("/api/workbench")
public class WorkbenchResourceController {
  private final ChatSpaceResourceProjection resources;

  public WorkbenchResourceController(ChatSpaceResourceProjection resources) {
    this.resources = resources;
  }

  @GetMapping("/environments")
  public List<ChatSpaceEnvironmentDTO> environments(StudioPrincipal actor) {
    return resources.environments(actor.userId());
  }

  @GetMapping("/agents")
  public List<ChatSpaceAgentDTO> agents(StudioPrincipal actor) {
    return resources.agents(actor.userId());
  }
}
