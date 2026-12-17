package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActorThreadDTO;

import java.util.List;
import java.util.Objects;

/** HTTP read boundary for the authenticated Actor's recent Threads. */
@RestController
@RequestMapping("/api/harness/actor-threads")
public class HarnessActorThreadController {
  private final HarnessActorThreadService service;

  public HarnessActorThreadController(HarnessActorThreadService service) {
    this.service = Objects.requireNonNull(service, "service");
  }

  @GetMapping
  public List<HarnessActorThreadDTO> list(StudioPrincipal principal) {
    return service.list(principal);
  }
}
