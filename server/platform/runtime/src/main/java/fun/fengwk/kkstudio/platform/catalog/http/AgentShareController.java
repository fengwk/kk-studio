package fun.fengwk.kkstudio.platform.catalog.http;

import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentShareCliDTO;
import fun.fengwk.kkstudio.platform.sharing.dto.ShareRecipientDTO;

import java.util.List;

@AllArgsConstructor
@RestController
@RequestMapping("/api/platform/agents/{id}/shares")
public class AgentShareController {
  private final AgentShareService service;

  @GetMapping
  public List<ShareRecipientDTO> listAgentShares(
      StudioPrincipal principal, @PathVariable("id") Long id) {
    return service.list(principal.userId(), id);
  }

  @PutMapping("/{userId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void shareAgent(
      StudioPrincipal principal, @PathVariable("id") Long id, @PathVariable("userId") Long userId) {
    service.share(principal.userId(), id, userId);
  }

  @DeleteMapping("/{userId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void unshareAgent(
      StudioPrincipal principal, @PathVariable("id") Long id, @PathVariable("userId") Long userId) {
    service.unshare(principal.userId(), id, userId);
  }

  @DeleteMapping("/me")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void leaveAgentShare(StudioPrincipal principal, @PathVariable("id") Long id) {
    service.leave(principal.userId(), id);
  }

  @GetMapping("/me/cli-permissions")
  public AgentShareCliDTO getAgentShareCliPermissions(
      StudioPrincipal principal, @PathVariable("id") Long id) {
    return new AgentShareCliDTO(service.effectiveCliPermissions(principal.userId(), id));
  }

  @PutMapping("/me/cli-permissions")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void setAgentShareCliPermissions(
      StudioPrincipal principal,
      @PathVariable("id") Long id,
      @RequestBody AgentShareCliDTO request) {
    service.setCliPermissions(principal.userId(), id, request.cliPermissions());
  }
}
