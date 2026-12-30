package fun.fengwk.kkstudio.studio.http;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.SpaceForks;
import fun.fengwk.kkstudio.studio.SpaceForks.Created;
import fun.fengwk.kkstudio.studio.SpaceForks.Request;
import fun.fengwk.kkstudio.studio.SpaceInput;

@RestController
public class SpaceForkController {
  private final SpaceForks forks;

  public SpaceForkController(SpaceForks forks) {
    this.forks = forks;
  }

  @PostMapping("/api/spaces/{spaceId}/forks")
  public Created fork(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody Request request) {
    return forks.create(actor.userId(), spaceId, SpaceInput.uuid(key), request);
  }
}
