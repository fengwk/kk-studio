package fun.fengwk.kkstudio.workspace.http;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.workspace.FolderService;
import fun.fengwk.kkstudio.workspace.WorkspaceInput;
import fun.fengwk.kkstudio.workspace.WorkspaceResources;
import fun.fengwk.kkstudio.workspace.WorkspaceService;
import fun.fengwk.kkstudio.workspace.WorkspaceSessions;
import fun.fengwk.kkstudio.workspace.WorkspaceTreeService;
import fun.fengwk.kkstudio.workspace.dto.BranchCreatedDTO;
import fun.fengwk.kkstudio.workspace.dto.CanvasCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.FolderCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.FolderCreatedDTO;
import fun.fengwk.kkstudio.workspace.dto.FolderPatchDTO;
import fun.fengwk.kkstudio.workspace.dto.ForkCreatedDTO;
import fun.fengwk.kkstudio.workspace.dto.ResourcePatchDTO;
import fun.fengwk.kkstudio.workspace.dto.ResourceRefDTO;
import fun.fengwk.kkstudio.workspace.dto.SessionCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.SessionCreatedDTO;
import fun.fengwk.kkstudio.workspace.dto.ThreadRenameDTO;
import fun.fengwk.kkstudio.workspace.dto.TurnCutDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceResourceKind;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceThreadPlacementDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceTreeDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceTreeVersionDTO;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceController {
  private final WorkspaceService spaces;
  private final FolderService folders;
  private final WorkspaceTreeService tree;
  private final WorkspaceResources resources;
  private final WorkspaceSessions sessions;

  WorkspaceController(
      WorkspaceService spaces,
      FolderService folders,
      WorkspaceTreeService tree,
      WorkspaceResources resources,
      WorkspaceSessions sessions) {
    this.spaces = spaces;
    this.folders = folders;
    this.tree = tree;
    this.resources = resources;
    this.sessions = sessions;
  }

  static WorkspaceDTO toDto(WorkspaceService.Space space) {
    return new WorkspaceDTO(
        space.id(),
        space.title(),
        space.archivedAt() == null ? null : space.archivedAt().toInstant(),
        Long.toString(space.version()),
        space.defaultAgentName(),
        space.defaultEnvironmentId(),
        space.defaultYoloEnabled());
  }

  @GetMapping
  public List<WorkspaceDTO> list(StudioPrincipal actor) {
    return spaces.list(actor).stream().map(WorkspaceController::toDto).toList();
  }

  @GetMapping("/{workspaceId}/tree")
  public WorkspaceTreeDTO tree(StudioPrincipal actor, @PathVariable UUID workspaceId) {
    return tree.tree(actor, workspaceId);
  }

  @PostMapping("/{workspaceId}/folders")
  public FolderCreatedDTO createFolder(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody FolderCreateDTO request) {
    var result =
        folders.create(
            actor,
            workspaceId,
            WorkspaceInput.uuid(key),
            new FolderService.Create(
                request.parentId(),
                request.name(),
                WorkspaceInput.version(request.expectedTreeVersion())));
    return new FolderCreatedDTO(result.id(), Long.toString(result.treeVersion()));
  }

  @PatchMapping("/{workspaceId}/folders/{folderId}")
  public WorkspaceTreeVersionDTO patchFolder(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID folderId,
      @RequestBody FolderPatchDTO request) {
    if (request.name() != null) {
      if (request.expectedTreeVersion() != null
          || request.parentId() != null
          || request.beforeId() != null) {
        throw WorkspaceInput.invalid("Rename and move are separate operations");
      }
      return WorkspaceTreeVersionDTO.of(
          folders.rename(actor, workspaceId, folderId, request.name()));
    }
    return WorkspaceTreeVersionDTO.of(
        folders.move(
            actor,
            workspaceId,
            folderId,
            request.parentId(),
            request.beforeId(),
            WorkspaceInput.version(request.expectedTreeVersion())));
  }

  @DeleteMapping("/{workspaceId}/folders/{folderId}")
  public WorkspaceTreeVersionDTO deleteFolder(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID folderId,
      @RequestParam String expectedTreeVersion) {
    return WorkspaceTreeVersionDTO.of(
        folders.delete(actor, workspaceId, folderId, WorkspaceInput.version(expectedTreeVersion)));
  }

  @PatchMapping("/{workspaceId}/resources/{kind}/{id}")
  public WorkspaceTreeVersionDTO patchResource(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable WorkspaceResourceKind kind,
      @PathVariable UUID id,
      @RequestBody ResourcePatchDTO request) {
    return WorkspaceTreeVersionDTO.of(
        resources.patch(
            actor,
            workspaceId,
            switch (kind) {
              case SESSION -> Kind.SESSION;
              case CANVAS -> Kind.CANVAS;
            },
            id,
            request));
  }

  @PostMapping("/{workspaceId}/canvases")
  public ResourceRefDTO createCanvas(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody CanvasCreateDTO request) {
    return resources.createCanvas(actor, workspaceId, WorkspaceInput.uuid(key), request);
  }

  @DeleteMapping("/{workspaceId}/canvases/{canvasId}")
  public WorkspaceTreeVersionDTO deleteCanvas(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID canvasId,
      @RequestParam String expectedTreeVersion,
      @RequestParam String expectedRevision) {
    return WorkspaceTreeVersionDTO.of(
        resources.deleteCanvas(
            actor,
            workspaceId,
            canvasId,
            WorkspaceInput.version(expectedTreeVersion),
            WorkspaceInput.version(expectedRevision)));
  }

  @PostMapping("/{workspaceId}/sessions")
  public SessionCreatedDTO createSession(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody SessionCreateDTO request) {
    return sessions.create(actor, workspaceId, WorkspaceInput.uuid(key), request);
  }

  @PostMapping("/{workspaceId}/sessions/{id}/branches")
  public BranchCreatedDTO branch(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody TurnCutDTO request) {
    return sessions.branch(actor, workspaceId, id, WorkspaceInput.uuid(key), request);
  }

  @PostMapping("/{workspaceId}/sessions/{id}/forks")
  public ForkCreatedDTO fork(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody TurnCutDTO request) {
    return sessions.fork(actor, workspaceId, id, WorkspaceInput.uuid(key), request);
  }

  @GetMapping("/{workspaceId}/threads/{id}")
  public WorkspaceThreadPlacementDTO thread(
      StudioPrincipal actor, @PathVariable UUID workspaceId, @PathVariable UUID id) {
    return tree.thread(actor, workspaceId, id);
  }

  @PatchMapping("/{workspaceId}/threads/{id}")
  public WorkspaceThreadPlacementDTO renameThread(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID id,
      @RequestBody ThreadRenameDTO request) {
    return sessions.rename(actor, workspaceId, id, request);
  }

  @DeleteMapping("/{workspaceId}/threads/{id}")
  public WorkspaceTreeVersionDTO deleteThread(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID id,
      @RequestParam String expectedTreeVersion,
      @RequestParam String expectedVersion) {
    return WorkspaceTreeVersionDTO.of(
        sessions.deleteThread(
            actor,
            workspaceId,
            id,
            WorkspaceInput.version(expectedTreeVersion),
            WorkspaceInput.version(expectedVersion)));
  }

  @DeleteMapping("/{workspaceId}/sessions/{id}")
  public WorkspaceTreeVersionDTO deleteSession(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @PathVariable UUID id,
      @RequestParam String expectedTreeVersion) {
    return WorkspaceTreeVersionDTO.of(
        sessions.deleteSession(
            actor, workspaceId, id, WorkspaceInput.version(expectedTreeVersion)));
  }
}
