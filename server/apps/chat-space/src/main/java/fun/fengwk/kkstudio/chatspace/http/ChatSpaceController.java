package fun.fengwk.kkstudio.chatspace.http;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectory;
import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessions;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.ChatSpaceTreeProjection;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceAgentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceArchiveDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceEnvironmentDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceGroupPositionDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMemberRequestDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpacePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionPatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionPositionDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceTreeDTO;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/chat-spaces")
public class ChatSpaceController {
  private static final String DEFAULT_TITLE = "My ChatSpace";

  private final ChatSpaceService spaces;
  private final ChatSpaceDirectory directory;
  private final ChatSpaceShares shares;
  private final SpaceDirectoryInputs directoryInputs;
  private final EnvironmentService environmentService;
  private final AgentService agentService;
  private final ChatSpaceSessions sessions;
  private final ChatSpaceSessionCreation sessionCreation;
  private final ChatSpaceTreeProjection treeProjection;

  public ChatSpaceController(
      ChatSpaceService spaces,
      ChatSpaceDirectory directory,
      ChatSpaceShares shares,
      SpaceDirectoryInputs directoryInputs,
      EnvironmentService environmentService,
      AgentService agentService,
      ChatSpaceSessions sessions,
      ChatSpaceSessionCreation sessionCreation,
      ChatSpaceTreeProjection treeProjection) {
    this.spaces = spaces;
    this.directory = directory;
    this.shares = shares;
    this.directoryInputs = directoryInputs;
    this.environmentService = environmentService;
    this.agentService = agentService;
    this.sessions = sessions;
    this.sessionCreation = sessionCreation;
    this.treeProjection = treeProjection;
  }

  @GetMapping
  public List<ChatSpaceDTO> list(StudioPrincipal actor) {
    return spaces.openWorkbench(actor.userId(), DEFAULT_TITLE).stream()
        .map(ChatSpaceController::toDto)
        .toList();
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

  @PutMapping("/{spaceId}/archive")
  public ChatSpaceDTO archive(
      StudioPrincipal actor, @PathVariable Long spaceId, @RequestBody ChatSpaceArchiveDTO request) {
    return toDto(
        spaces.setArchived(
            actor.userId(),
            spaceId,
            ChatSpaceInput.version(request.expectedVersion()),
            request.archived()));
  }

  @GetMapping("/{spaceId}/members")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceMemberDTO> members(StudioPrincipal actor, @PathVariable Long spaceId) {
    var members = spaces.members(actor.userId(), spaceId);
    Map<Long, String> usernames =
        directoryInputs
            .usersByIds(members.stream().map(ChatSpaceService.Member::userId).toList())
            .stream()
            .collect(
                Collectors.toMap(
                    SpaceDirectoryInputs.User::id, SpaceDirectoryInputs.User::username));
    return members.stream()
        .map(
            member ->
                new ChatSpaceMemberDTO(
                    member.userId(), member.role(), usernames.get(member.userId())))
        .toList();
  }

  @PutMapping("/{spaceId}/members/{userId}")
  public void putMember(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long userId,
      @RequestBody ChatSpaceMemberRequestDTO request) {
    ChatSpaceInput.requireId(userId);
    spaces.putMember(actor.userId(), spaceId, userId, request.role());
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
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<SpaceDirectoryInputs.User> userDirectory(
      StudioPrincipal actor, @PathVariable Long spaceId) {
    spaces.requireMember(actor.userId(), spaceId);
    return directoryInputs.enabledUsers();
  }

  @GetMapping("/{spaceId}/environments")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceEnvironmentDTO> environments(
      StudioPrincipal actor, @PathVariable Long spaceId) {
    List<Long> shared = shares.sharedEnvironments(actor.userId(), spaceId);
    var sharedIds = Set.copyOf(shared);
    return directoryInputs.environments(actor.userId(), shared).stream()
        .map(
            environment -> {
              var summary =
                  environmentService.connectionSummary(EnvironmentId.of(environment.id()));
              var status = summary.status();
              return new ChatSpaceEnvironmentDTO(
                  environment.id(),
                  environment.name(),
                  environment.ownerId(),
                  sharedIds.contains(environment.id()),
                  status.status(),
                  status.statusExpiresAt(),
                  summary.capabilities());
            })
        .toList();
  }

  @GetMapping("/{spaceId}/agents")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ChatSpaceAgentDTO> agents(StudioPrincipal actor, @PathVariable Long spaceId) {
    List<Long> shared = shares.sharedAgents(actor.userId(), spaceId);
    Set<Long> sharedIds = Set.copyOf(shared);
    var candidates = directoryInputs.agentCandidates(actor.userId(), shared);
    return agentService.sharedProjections(candidates).stream()
        .map(
            agent ->
                new ChatSpaceAgentDTO(
                    agent.id(),
                    agent.ownerId(),
                    sharedIds.contains(agent.id()),
                    agent.name(),
                    agent.description(),
                    agent.driver(),
                    agent.runtime(),
                    agent.environmentId(),
                    agent.environmentName(),
                    agent.environmentReady()))
        .toList();
  }

  @PutMapping("/{spaceId}/environments/{id}")
  public void shareEnvironment(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long id) {
    ChatSpaceInput.requireId(id);
    shares.share(actor.userId(), spaceId, AssetKind.ENVIRONMENT, id);
  }

  @DeleteMapping("/{spaceId}/environments/{id}")
  public void unshareEnvironment(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long id) {
    ChatSpaceInput.requireId(id);
    shares.unshare(actor.userId(), spaceId, AssetKind.ENVIRONMENT, id);
  }

  @PutMapping("/{spaceId}/agents/{id}")
  public void shareAgent(StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long id) {
    ChatSpaceInput.requireId(id);
    shares.share(actor.userId(), spaceId, AssetKind.AGENT, id);
  }

  @DeleteMapping("/{spaceId}/agents/{id}")
  public void unshareAgent(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long id) {
    ChatSpaceInput.requireId(id);
    shares.unshare(actor.userId(), spaceId, AssetKind.AGENT, id);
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

  @DeleteMapping("/{spaceId}/sessions/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeSession(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestParam String expectedGroupId) {
    ChatSpaceInput.requireId(id);
    Long group = expectedGroupId.equals("root") ? null : ChatSpaceInput.id(expectedGroupId);
    sessions.remove(actor.userId(), spaceId, new ChatSpaceSessions.Remove(id, group));
  }

  @PostMapping("/{spaceId}/trash/{id}/delete-confirmation")
  public ChatSpaceSessions.DeletePreview prepareTrashDelete(
      StudioPrincipal actor, @PathVariable Long spaceId, @PathVariable Long id) {
    ChatSpaceInput.requireId(id);
    return sessions.prepareDelete(actor.userId(), spaceId, id);
  }

  @DeleteMapping("/{spaceId}/trash/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteTrash(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestHeader("Trash-Confirmation") UUID confirmation) {
    ChatSpaceInput.requireId(id);
    sessions.deletePermanently(
        actor.userId(), spaceId, new ChatSpaceSessions.ConfirmedDelete(id, confirmation));
  }

  @GetMapping("/{spaceId}/trash")
  public List<ChatSpaceSessions.TrashItem> trash(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @RequestParam(required = false) String from,
      @RequestParam(defaultValue = "20") int limit) {
    return sessions.trash(
        actor.userId(), spaceId, from == null ? null : ChatSpaceInput.id(from), limit);
  }

  public record TrashRestoreDTO(@JsonProperty(required = true) @Nullable Long parentId) {}

  @PostMapping("/{spaceId}/trash/{id}/restore")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void restore(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long id,
      @RequestBody TrashRestoreDTO request) {
    ChatSpaceInput.requireId(id);
    sessions.restore(
        actor.userId(), spaceId, new ChatSpaceSessions.Restore(id, request.parentId()));
  }

  private static ChatSpaceDTO toDto(ChatSpaceService.Space space) {
    return new ChatSpaceDTO(
        space.id(),
        space.title(),
        space.defaultForUserId(),
        space.archivedAt(),
        Long.toString(space.version()));
  }
}
