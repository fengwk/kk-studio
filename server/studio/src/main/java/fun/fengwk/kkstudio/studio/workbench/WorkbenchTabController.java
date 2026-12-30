package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.List;

@RestController
@RequestMapping("/api/workbench/tabs")
public class WorkbenchTabController {
  private final WorkbenchTabs tabs;

  public WorkbenchTabController(WorkbenchTabs tabs) {
    this.tabs = tabs;
  }

  @GetMapping
  public List<TabDTO> list(StudioPrincipal actor) {
    return tabs.list(actor.userId());
  }

  @PostMapping
  public TabDTO create(StudioPrincipal actor, @RequestBody JsonNode request) {
    return tabs.create(actor.userId(), request);
  }

  @PatchMapping("/{id}")
  public TabDTO patch(
      StudioPrincipal actor, @PathVariable String id, @RequestBody JsonNode request) {
    return tabs.patch(actor.userId(), id, request);
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      StudioPrincipal actor, @PathVariable String id, @RequestParam String expectedVersion) {
    tabs.delete(actor.userId(), id, expectedVersion);
  }
}
