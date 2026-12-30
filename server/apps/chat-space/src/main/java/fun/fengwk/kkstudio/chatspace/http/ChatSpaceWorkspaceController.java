package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildPreviewDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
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
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long environmentId) {
    return workspaces.capability(actor.userId(), spaceId, environmentId);
  }

  @GetMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace")
  public ChatSpaceThreadWorkspaceDTO workspace(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long threadId) {
    ChatSpaceInput.requireId(threadId);
    return workspaces.workspace(actor.userId(), spaceId, threadId);
  }

  @PostMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation")
  public ChatSpaceWorkspaceRebuildPreviewDTO preview(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long threadId) {
    ChatSpaceInput.requireId(threadId);
    return workspaces.preview(actor.userId(), spaceId, threadId);
  }

  @PostMapping("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild")
  public ChatSpaceThreadWorkspaceDTO rebuild(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @RequestBody(required = false) ChatSpaceWorkspaceRebuildDTO request) {
    ChatSpaceInput.requireId(threadId);
    UUID token = request == null ? null : Uuids.parseCanonicalOrNull(request.confirmation());
    if (token == null) {
      throw DomainException.validation("confirmation", "Rebuild requires a confirmation token");
    }
    return workspaces.rebuild(actor.userId(), spaceId, threadId, token);
  }

  @GetMapping(
      "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}")
  public ChatSpaceWorkspaceCheckpointDTO checkpoint(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @PathVariable Long turnEndEntryId) {
    ChatSpaceInput.requireId(threadId);
    ChatSpaceInput.requireId(turnEndEntryId);
    return workspaces.checkpoint(actor.userId(), spaceId, threadId, turnEndEntryId);
  }
}
