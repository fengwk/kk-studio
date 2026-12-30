package fun.fengwk.kkstudio.studio.http;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.SpaceInput;
import fun.fengwk.kkstudio.studio.SpaceWorkspaces;
import fun.fengwk.kkstudio.studio.dto.SpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceRebuildDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceRebuildPreviewDTO;

import java.util.UUID;

/** Public workspace capability, state, historical checkpoint and baseline rebuild endpoints. */
@RestController
public class SpaceWorkspaceController {
  private final SpaceWorkspaces workspaces;

  public SpaceWorkspaceController(SpaceWorkspaces workspaces) {
    this.workspaces = workspaces;
  }

  @GetMapping("/api/spaces/{spaceId}/environments/{environmentId}/workspace-capability")
  public SpaceWorkspaceCapabilityDTO capability(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long environmentId) {
    return workspaces.capability(actor.userId(), spaceId, environmentId);
  }

  @GetMapping("/api/spaces/{spaceId}/threads/{threadId}/workspace")
  public SpaceThreadWorkspaceDTO workspace(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long threadId) {
    SpaceInput.requireId(threadId);
    return workspaces.workspace(actor.userId(), spaceId, threadId);
  }

  @PostMapping("/api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation")
  public SpaceWorkspaceRebuildPreviewDTO preview(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long threadId) {
    SpaceInput.requireId(threadId);
    return workspaces.preview(actor.userId(), spaceId, threadId);
  }

  @PostMapping("/api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild")
  public SpaceThreadWorkspaceDTO rebuild(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @RequestBody(required = false) SpaceWorkspaceRebuildDTO request) {
    SpaceInput.requireId(threadId);
    UUID token = request == null ? null : Uuids.parseCanonicalOrNull(request.confirmation());
    if (token == null) {
      throw DomainException.validation("confirmation", "Rebuild requires a confirmation token");
    }
    return workspaces.rebuild(actor.userId(), spaceId, threadId, token);
  }

  @GetMapping("/api/spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}")
  public SpaceWorkspaceCheckpointDTO checkpoint(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @PathVariable Long turnEndEntryId) {
    SpaceInput.requireId(threadId);
    SpaceInput.requireId(turnEndEntryId);
    return workspaces.checkpoint(actor.userId(), spaceId, threadId, turnEndEntryId);
  }
}
