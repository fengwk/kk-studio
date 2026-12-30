package fun.fengwk.kkstudio.studio.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;
import fun.fengwk.kkstudio.studio.SpaceDirectory;
import fun.fengwk.kkstudio.studio.SpaceInput;
import fun.fengwk.kkstudio.studio.SpaceResourceProjection;
import fun.fengwk.kkstudio.studio.SpaceService;
import fun.fengwk.kkstudio.studio.SpaceSessionCreation;
import fun.fengwk.kkstudio.studio.SpaceSessions;
import fun.fengwk.kkstudio.studio.SpaceTreeProjection;
import fun.fengwk.kkstudio.studio.dto.SpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceDeleteDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceEnvironmentDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceFolderCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceFolderCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceFolderPatchDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceFolderPositionDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceMemberDTO;
import fun.fengwk.kkstudio.studio.dto.SpacePatchDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionPatchDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceSessionPositionDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceThreadPatchDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceTransferDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceTreeDTO;

import java.util.List;

@RestController
@RequestMapping("/api/spaces")
public class SpaceController {

  private final SpaceService spaces;
  private final SpaceDirectory directory;
  private final SpaceResourceProjection resources;
  private final SpaceSessions sessions;
  private final SpaceSessionCreation sessionCreation;
  private final SpaceTreeProjection treeProjection;

  public SpaceController(
      SpaceService spaces,
      SpaceDirectory directory,
      SpaceResourceProjection resources,
      SpaceSessions sessions,
      SpaceSessionCreation sessionCreation,
      SpaceTreeProjection treeProjection) {
    this.spaces = spaces;
    this.directory = directory;
    this.resources = resources;
    this.sessions = sessions;
    this.sessionCreation = sessionCreation;
    this.treeProjection = treeProjection;
  }

  @GetMapping
  public List<SpaceDTO> list(StudioPrincipal actor) {
    return spaces.openWorkbench(actor.userId()).stream().map(SpaceController::toDto).toList();
  }

  @PostMapping
  public SpaceDTO create(StudioPrincipal actor, @RequestBody SpaceCreateDTO request) {
    return toDto(spaces.create(actor.userId(), request.title()));
  }

  @PatchMapping("/{spaceId}")
  public SpaceDTO rename(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody SpacePatchDTO request) {
    return toDto(
        spaces.rename(
            actor.userId(),
            spaceId,
            SpaceInput.version(request.expectedVersion()),
            request.title()));
  }

  @PutMapping("/{spaceId}/owner")
  public SpaceDTO transfer(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody SpaceTransferDTO request) {
    SpaceInput.requireId(request.userId());
    return toDto(
        spaces.transfer(
            actor.userId(),
            spaceId,
            request.userId(),
            SpaceInput.version(request.expectedVersion())));
  }

  @DeleteMapping("/{spaceId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody SpaceDeleteDTO request) {
    spaces.delete(
        actor.userId(), spaceId, SpaceInput.version(request.expectedVersion()), request.name());
  }

  @GetMapping("/{spaceId}/members")
  public List<SpaceMemberDTO> members(StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.members(actor.userId(), spaceId);
  }

  @PutMapping("/{spaceId}/members/{userId}")
  public void putMember(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long userId) {
    SpaceInput.requireId(userId);
    spaces.putMember(actor.userId(), spaceId, userId);
  }

  @DeleteMapping("/{spaceId}/members/{userId}")
  public void removeMember(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long userId) {
    SpaceInput.requireId(userId);
    spaces.removeMember(actor.userId(), spaceId, userId);
  }

  @DeleteMapping("/{spaceId}/membership")
  public void leave(StudioPrincipal actor, @PathVariable Long spaceId) {
    spaces.removeMember(actor.userId(), spaceId, actor.userId());
  }

  @GetMapping("/{spaceId}/user-directory")
  public List<SpaceDirectoryInputs.User> userDirectory(
      StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.userDirectory(actor.userId(), spaceId);
  }

  @GetMapping("/{spaceId}/environments")
  public List<SpaceEnvironmentDTO> environments(StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.environments(actor.userId(), spaceId);
  }

  @GetMapping("/{spaceId}/agents")
  public List<SpaceAgentDTO> agents(StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.agents(actor.userId(), spaceId);
  }

  @GetMapping("/{spaceId}/tree")
  public SpaceTreeDTO tree(StudioPrincipal actor, @PathVariable Long spaceId) {
    return treeProjection.project(actor.userId(), spaceId);
  }

  @PostMapping("/{spaceId}/folders")
  public SpaceFolderCreatedDTO createFolder(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestBody SpaceFolderCreateDTO request) {
    var created =
        directory.createFolder(
            actor.userId(),
            spaceId,
            new SpaceDirectory.CreateFolder(request.parentId(), request.name()));
    return new SpaceFolderCreatedDTO(created.id());
  }

  @PatchMapping("/{spaceId}/folders/{folderId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void renameFolder(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long folderId,
      @RequestBody SpaceFolderPatchDTO request) {
    SpaceInput.requireId(folderId);
    directory.renameFolder(
        actor.userId(),
        spaceId,
        new SpaceDirectory.Rename(folderId, request.name(), request.expectedName()));
  }

  @DeleteMapping("/{spaceId}/folders/{folderId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteFolder(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long folderId) {
    SpaceInput.requireId(folderId);
    directory.deleteFolder(actor.userId(), spaceId, folderId);
  }

  @PutMapping("/{spaceId}/folders/{folderId}/position")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void moveFolder(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long folderId,
      @RequestBody SpaceFolderPositionDTO request) {
    SpaceInput.requireId(folderId);
    directory.moveFolder(
        actor.userId(),
        spaceId,
        new SpaceDirectory.Move(
            folderId,
            request.parentId(),
            request.expectedParentId(),
            request.beforeId(),
            request.afterId()));
  }

  @PutMapping("/{spaceId}/sessions/{id}/position")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void moveSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestBody SpaceSessionPositionDTO request) {
    SpaceInput.requireId(id);
    directory.moveSession(
        actor.userId(),
        spaceId,
        new SpaceDirectory.Move(
            id,
            request.folderId(),
            request.expectedFolderId(),
            request.beforeId(),
            request.afterId()));
  }

  @PostMapping("/{spaceId}/sessions")
  public SpaceSessionCreatedDTO createSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody SpaceSessionCreateDTO request) {
    return sessionCreation.create(actor.userId(), spaceId, SpaceInput.uuid(key), request);
  }

  @PostMapping("/{spaceId}/threads/{sourceId}/branches")
  public HarnessTurnReceiptDTO createBranch(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long sourceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody SpaceBranchCreateDTO request) {
    SpaceInput.requireId(sourceId);
    var receipt =
        sessionCreation.branch(actor.userId(), spaceId, sourceId, SpaceInput.uuid(key), request);
    return new HarnessTurnReceiptDTO(
        receipt.sessionId().toString(),
        receipt.threadId().toString(),
        receipt.commandSequence(),
        receipt.controlId().toString());
  }

  @PatchMapping("/{spaceId}/threads/{threadId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void renameBranch(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @RequestBody SpaceThreadPatchDTO request) {
    SpaceInput.requireId(threadId);
    sessions.renameBranch(
        actor.userId(),
        spaceId,
        new SpaceDirectory.Rename(threadId, request.name(), request.expectedName()));
  }

  @PatchMapping("/{spaceId}/sessions/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void renameSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestBody SpaceSessionPatchDTO request) {
    SpaceInput.requireId(id);
    sessions.rename(
        actor.userId(),
        spaceId,
        new SpaceDirectory.Rename(id, request.title(), request.expectedTitle()));
  }

  private static SpaceDTO toDto(SpaceService.Space space) {
    return new SpaceDTO(
        space.id(), space.title(), space.ownerUserId(), Long.toString(space.version()));
  }
}
