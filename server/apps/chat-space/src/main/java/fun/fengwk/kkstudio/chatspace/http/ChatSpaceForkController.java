package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceForks;
import fun.fengwk.kkstudio.chatspace.ChatSpaceForks.Created;
import fun.fengwk.kkstudio.chatspace.ChatSpaceForks.Request;
import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.UUID;

@RestController
public class ChatSpaceForkController {
  private final ChatSpaceForks forks;

  public ChatSpaceForkController(ChatSpaceForks forks) {
    this.forks = forks;
  }

  @PostMapping("/api/chat-spaces/{spaceId}/forks")
  public Created fork(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody Request request) {
    return forks.create(actor.userId(), spaceId, ChatSpaceInput.uuid(key), request);
  }
}
