package fun.fengwk.kkstudio.platform.catalog.http;

import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentRestoreRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;

import java.util.List;
import java.util.UUID;

/** Owner-scoped Agent catalog HTTP contract. */
@AllArgsConstructor
@RequestMapping("/api/platform/agents")
@RestController
public class AgentController {
  private final AgentService agentService;

  @GetMapping
  public List<AgentDTO> listAgents(StudioPrincipal principal) {
    return agentService.listAgents(principal.userId());
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public AgentDTO createAgent(StudioPrincipal principal, @RequestBody AgentCreateDTO createDTO) {
    return agentService.createAgent(principal.userId(), createDTO);
  }

  @PutMapping("/{name}")
  public AgentDTO updateAgent(
      StudioPrincipal principal,
      @PathVariable("name") String name,
      @RequestBody AgentUpdateDTO updateDTO) {
    return agentService.updateAgent(principal.userId(), name, updateDTO);
  }

  @DeleteMapping("/{name}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteAgent(
      StudioPrincipal principal,
      @PathVariable("name") String name,
      @RequestParam("expectedVersion") long expectedVersion) {
    agentService.deleteAgent(principal.userId(), name, expectedVersion);
  }

  @PostMapping("/{name}/archive")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void archiveAgent(
      StudioPrincipal principal,
      @PathVariable("name") String name,
      @RequestParam("expectedVersion") long expectedVersion) {
    agentService.archiveAgent(principal.userId(), name, expectedVersion);
  }

  @PostMapping("/{agentId}/restore")
  public AgentDTO restoreAgent(
      StudioPrincipal principal,
      @PathVariable("agentId") UUID agentId,
      @RequestBody AgentRestoreRequestDTO request) {
    if (request.getVersion() == null) {
      throw DomainException.validation("agent", "version is required");
    }
    return agentService.restoreAgent(principal.userId(), agentId, request.getVersion());
  }
}
