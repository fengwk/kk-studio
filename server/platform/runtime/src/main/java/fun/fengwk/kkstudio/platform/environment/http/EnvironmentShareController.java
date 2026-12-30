package fun.fengwk.kkstudio.platform.environment.http;

import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.ShareRecipientDTO;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;

import java.util.List;

@AllArgsConstructor
@RestController
@RequestMapping("/api/platform/environments/{id}/shares")
public class EnvironmentShareController {
  private final EnvironmentShareService service;

  @GetMapping
  public List<ShareRecipientDTO> listEnvironmentShares(
      StudioPrincipal principal, @PathVariable("id") Long id) {
    return service.list(principal.userId(), id);
  }

  @PutMapping("/{userId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void shareEnvironment(
      StudioPrincipal principal, @PathVariable("id") Long id, @PathVariable("userId") Long userId) {
    service.share(principal.userId(), id, userId);
  }

  @DeleteMapping("/{userId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void unshareEnvironment(
      StudioPrincipal principal, @PathVariable("id") Long id, @PathVariable("userId") Long userId) {
    service.unshare(principal.userId(), id, userId);
  }

  @DeleteMapping("/me")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void leaveEnvironmentShare(StudioPrincipal principal, @PathVariable("id") Long id) {
    service.leave(principal.userId(), id);
  }
}
