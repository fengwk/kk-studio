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
import fun.fengwk.kkstudio.studio.ChatSpaceDirectory;
import fun.fengwk.kkstudio.studio.ChatSpaceInput;
import fun.fengwk.kkstudio.studio.ChatSpaceResourceProjection;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.studio.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.studio.ChatSpaceSessions;
import fun.fengwk.kkstudio.studio.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceDeleteDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupPatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceGroupPositionDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceMemberDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpacePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionPatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionPositionDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceThreadPatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTransferDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceTreeDTO;

import java.util.List;

@RestController
@RequestMapping("/api/chat-spaces")
public class ChatSpaceController {

  private final ChatSpaceService spaces;
  private final ChatSpaceDirectory directory;
  private final ChatSpaceResourceProjection resources;
  private final ChatSpaceSessions sessions;
  private final ChatSpaceSessionCreation sessionCreation;
  private final ChatSpaceTreeProjection treeProjection;

  public ChatSpaceController(
      ChatSpaceService spaces,
      ChatSpaceDirectory directory,
      ChatSpaceResourceProjection resources,
      ChatSpaceSessions sessions,
      ChatSpaceSessionCreation sessionCreation,
      ChatSpaceTreeProjection treeProjection) {
    this.spaces = spaces;
    this.directory = directory;
    this.resources = resources;
    this.sessions = sessions;
    this.sessionCreation = sessionCreation;
    this.treeProjection = treeProjection;
  }

  @GetMapping
  public List<ChatSpaceDTO> list(StudioPrincipal actor) {
    return spaces.openWorkbench(actor.userId()).stream().map(ChatSpaceController::toDto).toList();
  }

  @PostMapping
  public ChatSpaceDTO create(StudioPrincipal actor, @RequestBody ChatSpaceCreateDTO request) {
    return toDto(spaces.create(actor.userId(), request.title()));
  }

  @PatchMapping("/{spaceId}")
  public ChatSpaceDTO rename(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody ChatSpacePatchDTO request) {
    return toDto(
        spaces.rename(
            actor.userId(),
            spaceId,
            ChatSpaceInput.version(request.expectedVersion()),
            request.title()));
  }

  @PutMapping("/{spaceId}/owner")
  public ChatSpaceDTO transfer(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestBody ChatSpaceTransferDTO request) {
    ChatSpaceInput.requireId(request.userId());
    return toDto(
        spaces.transfer(
            actor.userId(),
            spaceId,
            request.userId(),
            ChatSpaceInput.version(request.expectedVersion())));
  }

  @DeleteMapping("/{spaceId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody ChatSpaceDeleteDTO request) {
    spaces.delete(
        actor.userId(), spaceId, ChatSpaceInput.version(request.expectedVersion()), request.name());
  }

  @GetMapping("/{spaceId}/members")
  public List<ChatSpaceMemberDTO> members(StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.members(actor.userId(), spaceId);
  }

  @PutMapping("/{spaceId}/members/{userId}")
  public void putMember(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long userId) {
    ChatSpaceInput.requireId(userId);
    spaces.putMember(actor.userId(), spaceId, userId);
  }

  @DeleteMapping("/{spaceId}/members/{userId}")
  public void removeMember(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long userId) {
    ChatSpaceInput.requireId(userId);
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
  public List<ChatSpaceEnvironmentDTO> environments(
      StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.environments(actor.userId(), spaceId);
  }

  @GetMapping("/{spaceId}/agents")
  public List<ChatSpaceAgentDTO> agents(StudioPrincipal actor, @PathVariable Long spaceId) {
    return resources.agents(actor.userId(), spaceId);
  }

  @GetMapping("/{spaceId}/tree")
  public ChatSpaceTreeDTO tree(StudioPrincipal actor, @PathVariable Long spaceId) {
    return treeProjection.project(actor.userId(), spaceId);
  }

  @PostMapping("/{spaceId}/groups")
  public ChatSpaceGroupCreatedDTO createGroup(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestBody ChatSpaceGroupCreateDTO request) {
    var created =
        directory.createGroup(
            actor.userId(),
            spaceId,
            new ChatSpaceDirectory.CreateGroup(request.parentId(), request.name()));
    return new ChatSpaceGroupCreatedDTO(created.id());
  }

  @PatchMapping("/{spaceId}/groups/{groupId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void renameGroup(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long groupId,
      @RequestBody ChatSpaceGroupPatchDTO request) {
    ChatSpaceInput.requireId(groupId);
    directory.renameGroup(
        actor.userId(),
        spaceId,
        new ChatSpaceDirectory.Rename(groupId, request.name(), request.expectedName()));
  }

  @DeleteMapping("/{spaceId}/groups/{groupId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteGroup(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long groupId) {
    ChatSpaceInput.requireId(groupId);
    directory.deleteGroup(actor.userId(), spaceId, groupId);
  }

  @PutMapping("/{spaceId}/groups/{groupId}/position")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void moveGroup(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long groupId,
      @RequestBody ChatSpaceGroupPositionDTO request) {
    ChatSpaceInput.requireId(groupId);
    directory.moveGroup(
        actor.userId(),
        spaceId,
        new ChatSpaceDirectory.Move(
            groupId,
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
      @RequestBody ChatSpaceSessionPositionDTO request) {
    ChatSpaceInput.requireId(id);
    directory.moveSession(
        actor.userId(),
        spaceId,
        new ChatSpaceDirectory.Move(
            id,
            request.groupId(),
            request.expectedGroupId(),
            request.beforeId(),
            request.afterId()));
  }

  @PostMapping("/{spaceId}/sessions")
  public ChatSpaceSessionCreatedDTO createSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceSessionCreateDTO request) {
    return sessionCreation.create(actor.userId(), spaceId, ChatSpaceInput.uuid(key), request);
  }

  @PostMapping("/{spaceId}/threads/{sourceId}/branches")
  public HarnessTurnReceiptDTO createBranch(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long sourceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceBranchCreateDTO request) {
    ChatSpaceInput.requireId(sourceId);
    var receipt =
        sessionCreation.branch(
            actor.userId(), spaceId, sourceId, ChatSpaceInput.uuid(key), request);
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
      @RequestBody ChatSpaceThreadPatchDTO request) {
    ChatSpaceInput.requireId(threadId);
    sessions.renameBranch(
        actor.userId(),
        spaceId,
        new ChatSpaceDirectory.Rename(threadId, request.name(), request.expectedName()));
  }

  @PatchMapping("/{spaceId}/sessions/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void renameSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestBody ChatSpaceSessionPatchDTO request) {
    ChatSpaceInput.requireId(id);
    sessions.rename(
        actor.userId(),
        spaceId,
        new ChatSpaceDirectory.Rename(id, request.title(), request.expectedTitle()));
  }

  private static ChatSpaceDTO toDto(ChatSpaceService.Space space) {
    return new ChatSpaceDTO(
        space.id(), space.title(), space.ownerUserId(), Long.toString(space.version()));
  }
}
