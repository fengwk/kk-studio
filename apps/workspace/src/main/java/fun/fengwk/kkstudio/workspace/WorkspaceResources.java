package fun.fengwk.kkstudio.workspace;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.canvas.CanvasDocuments;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.workspace.dto.CanvasCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.ResourcePatchDTO;
import fun.fengwk.kkstudio.workspace.dto.ResourceRefDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceResourceKind;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class WorkspaceResources {
  private final WorkspaceService spaces;
  private final WorkspacePlacements placements;
  private final CanvasDocuments canvases;
  private final ObjectProvider<HarnessRuntime> runtime;
  private final HarnessPlacementQuery harness;

  WorkspaceResources(
      WorkspaceService spaces,
      WorkspacePlacements placements,
      CanvasDocuments canvases,
      ObjectProvider<HarnessRuntime> runtime,
      HarnessPlacementQuery harness) {
    this.spaces = spaces;
    this.placements = placements;
    this.canvases = canvases;
    this.runtime = runtime;
    this.harness = harness;
  }

  @Transactional
  public ResourceRefDTO createCanvas(
      StudioPrincipal actor, UUID spaceId, UUID key, CanvasCreateDTO request) {
    var space = spaces.lock(actor, spaceId);
    var scope = WorkspaceService.derivedId("actor-workspace", actor.userId(), spaceId);
    var id = WorkspaceService.derivedId("canvas", scope, key);
    var hash = WorkspacePlacements.fingerprint(request);
    var replay = placements.replay(spaceId, id, hash);
    if (replay.isPresent()) {
      return new ResourceRefDTO(
          WorkspaceResourceKind.CANVAS, id, replay.get().createdTreeVersion().toString());
    }
    WorkspaceService.requireTreeVersion(
        space, WorkspaceInput.version(request.expectedTreeVersion()));
    placements.requireFolder(spaceId, request.folderId());
    canvases.create(id, request.title());
    placements.insert(
        spaceId, request.folderId(), id, Kind.CANVAS, null, hash, space.treeVersion() + 1, null);
    return new ResourceRefDTO(
        WorkspaceResourceKind.CANVAS, id, Long.toString(spaces.advance(spaceId)));
  }

  @Transactional
  public long patch(
      StudioPrincipal actor, UUID spaceId, Kind kind, UUID id, ResourcePatchDTO request) {
    var space = spaces.lock(actor, spaceId);
    var edge = placements.require(spaceId, id, kind);
    if (request.title() != null) {
      if (request.expectedTreeVersion() != null
          || request.folderId() != null
          || request.beforeId() != null) {
        throw WorkspaceInput.invalid("Rename and move are separate operations");
      }
      String title = WorkspaceService.name(request.title(), "title");
      if (kind == Kind.SESSION) {
        var rename = new RenameSessionCommand(id, title);
        String currentTitle =
            harness.sessions(List.of(id)).stream()
                .findFirst()
                .map(HarnessPlacementQuery.SessionTitle::title)
                .orElseThrow(WorkspaceService::resourceNotFound);
        runtime.getObject().renameSession(rename);
        if (currentTitle.equals(rename.name())) {
          return space.treeVersion();
        }
      } else {
        if (Objects.equals(canvases.findTitles(List.of(id)).get(id), title)) {
          return space.treeVersion();
        }
        canvases.rename(id, title);
      }
      return spaces.advance(spaceId);
    }
    WorkspaceService.requireTreeVersion(
        space, WorkspaceInput.version(request.expectedTreeVersion()));
    placements.move(spaceId, edge, request.folderId(), request.beforeId());
    return spaces.advance(spaceId);
  }

  @Transactional
  public long deleteCanvas(
      StudioPrincipal actor, UUID spaceId, UUID id, long treeVersion, long revision) {
    var space = spaces.lock(actor, spaceId);
    var edge = placements.require(spaceId, id, Kind.CANVAS);
    WorkspaceService.requireTreeVersion(space, treeVersion);
    placements.delete(spaceId, edge);
    canvases.delete(id, revision);
    return spaces.advance(spaceId);
  }
}
