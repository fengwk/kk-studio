package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.chatspace.ChatSpaceMerges;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStateDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

/** User-initiated workspace merge status and idempotent start endpoints. */
@RestController
public class ChatSpaceMergeController {
  private final ChatSpaceMerges merges;

  public ChatSpaceMergeController(ChatSpaceMerges merges) {
    this.merges = merges;
  }

  @GetMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/merge")
  public ChatSpaceMergeStateDTO status(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long threadId) {
    ChatSpaceInput.requireId(threadId);
    return merges.status(actor.userId(), spaceId, threadId);
  }

  @PostMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/merge")
  public ChatSpaceMergeDTO start(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceMergeCreateDTO request) {
    return merges.start(actor.userId(), spaceId, threadId, ChatSpaceInput.uuid(key), request);
  }
}
