package fun.fengwk.kkstudio.workspace.http;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.workspace.WorkspaceInput;
import fun.fengwk.kkstudio.workspace.WorkspaceService;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceMemberDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspacePatchDTO;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/workspaces")
public class WorkspaceAdminController {
  private final WorkspaceService spaces;

  WorkspaceAdminController(WorkspaceService spaces) {
    this.spaces = spaces;
  }

  @GetMapping
  public List<WorkspaceDTO> list(StudioPrincipal actor) {
    return spaces.adminList(actor).stream().map(WorkspaceController::toDto).toList();
  }

  @PostMapping
  public WorkspaceDTO create(
      StudioPrincipal actor,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody WorkspaceCreateDTO request) {
    return WorkspaceController.toDto(
        spaces.create(
            actor,
            WorkspaceInput.uuid(key),
            new WorkspaceService.Create(
                request.title(),
                request.rootFolderName(),
                request.defaultAgentName(),
                request.defaultEnvironmentId(),
                Boolean.TRUE.equals(request.defaultYoloEnabled()))));
  }

  @PatchMapping("/{workspaceId}")
  public WorkspaceDTO patch(
      StudioPrincipal actor,
      @PathVariable UUID workspaceId,
      @RequestBody WorkspacePatchDTO request) {
    if (request.title() == null
        && request.archived() == null
        && !request.hasDefaultAgentName()
        && !request.hasDefaultEnvironmentId()
        && request.defaultYoloEnabled() == null) {
      throw WorkspaceInput.invalid("At least one workspace change is required");
    }
    return WorkspaceController.toDto(
        spaces.patch(
            actor,
            workspaceId,
            new WorkspaceService.Patch(
                WorkspaceInput.version(request.expectedVersion()),
                request.title(),
                request.archived(),
                request.hasDefaultAgentName()
                    ? new WorkspaceService.Change<>(request.defaultAgentName())
                    : null,
                request.hasDefaultEnvironmentId()
                    ? new WorkspaceService.Change<>(request.defaultEnvironmentId())
                    : null,
                request.defaultYoloEnabled())));
  }

  @GetMapping("/{workspaceId}/members")
  public List<WorkspaceMemberDTO> members(StudioPrincipal actor, @PathVariable UUID workspaceId) {
    return spaces.members(actor, workspaceId).stream()
        .map(user -> new WorkspaceMemberDTO(user.userId(), user.username(), user.enabled()))
        .toList();
  }

  @PutMapping("/{workspaceId}/members/{userId}")
  public ResponseEntity<Void> addMember(
      StudioPrincipal actor, @PathVariable UUID workspaceId, @PathVariable UUID userId) {
    spaces.addMember(actor, workspaceId, userId);
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/{workspaceId}/members/{userId}")
  public ResponseEntity<Void> removeMember(
      StudioPrincipal actor, @PathVariable UUID workspaceId, @PathVariable UUID userId) {
    spaces.removeMember(actor, workspaceId, userId);
    return ResponseEntity.noContent().build();
  }
}
