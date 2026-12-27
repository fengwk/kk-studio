package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.UUID;

/** Public workspace capability, state, historical checkpoint and baseline rebuild endpoints. */
@RestController
public class ChatSpaceWorkspaceController {
  private final ChatSpaceWorkspaces workspaces;

  public ChatSpaceWorkspaceController(ChatSpaceWorkspaces workspaces) {
    this.workspaces = workspaces;
  }

  @GetMapping("/api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability")
  public ChatSpaceWorkspaceCapabilityDTO capability(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID environmentId) {
    return workspaces.capability(actor.userId(), spaceId, environmentId);
  }

  @GetMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace")
  public ChatSpaceThreadWorkspaceDTO workspace(
      StudioPrincipal actor, @PathVariable UUID spaceId, @PathVariable UUID threadId) {
    return workspaces.workspace(actor.userId(), spaceId, threadId);
  }

  /** The explicit POST rebuild action is itself the confirmation; an explicit false is rejected. */
  @PostMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild")
  public ChatSpaceThreadWorkspaceDTO rebuild(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID threadId,
      @RequestBody(required = false) ChatSpaceWorkspaceRebuildDTO request) {
    if (request != null && Boolean.FALSE.equals(request.confirm())) {
      throw DomainException.validation("confirm", "Explicit rebuild confirmation is required");
    }
    return workspaces.rebuild(actor.userId(), spaceId, threadId);
  }

  @GetMapping(
      "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}")
  public ChatSpaceWorkspaceCheckpointDTO checkpoint(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID threadId,
      @PathVariable UUID turnEndEntryId) {
    return workspaces.checkpoint(actor.userId(), spaceId, threadId, turnEndEntryId);
  }
}
