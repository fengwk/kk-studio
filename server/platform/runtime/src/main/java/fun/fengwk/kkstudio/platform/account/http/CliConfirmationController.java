package fun.fengwk.kkstudio.platform.account.http;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.CliConfirmationDTO;

import java.util.UUID;

@RestController
@RequestMapping("/api/me/cli-confirmations/{requestId}")
public class CliConfirmationController {
  private final CliConfirmations confirmations;

  public CliConfirmationController(CliConfirmations confirmations) {
    this.confirmations = confirmations;
  }

  @GetMapping
  public ResponseEntity<CliConfirmationDTO> inspect(
      StudioPrincipal actor, @PathVariable UUID requestId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(confirmations.inspect(actor.userId(), requestId));
  }

  @PostMapping
  public ResponseEntity<CliConfirmationDTO.Approved> approve(
      StudioPrincipal actor,
      @PathVariable UUID requestId,
      @RequestBody CliConfirmationDTO.Request body) {
    String token = confirmations.approve(actor.userId(), requestId, body.name());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new CliConfirmationDTO.Approved(token));
  }
}
